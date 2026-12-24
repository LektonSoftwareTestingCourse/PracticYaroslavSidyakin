#!/usr/bin/env python3
import argparse
import base64
from collections import Counter
from datetime import datetime, timezone
import json
import math
import shutil
from pathlib import Path
import subprocess
import threading
import time
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "services/target/practice-8/load"
BASE = ["docker", "compose", "--env-file", "infra/practice-8/stack.env", "-p", "practice8",
        "-f", "docker-compose.yaml", "-f", "infra/practice-8/compose.yaml", "--profile", "observability"]
MODULES = ["gateway", "card-management", "switch", "authorization", "transaction-logger", "bin-lookup",
           "notification-service", "merchant-acquirer", "terminal-simulator"]


def save(name, value):
    (OUT / name).write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n")


def command(args, log, attempts=1):
    print("+ " + " ".join(args), flush=True)
    with (OUT / log).open("w") as output:
        for attempt in range(1, attempts + 1):
            output.write(f"Attempt {attempt}/{attempts}\n")
            output.flush()
            result = subprocess.run(args, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT)
            if result.returncode == 0:
                return
        raise subprocess.CalledProcessError(result.returncode, args)


def url(service, internal=8080):
    port = subprocess.check_output(BASE + ["port", service, str(internal)], cwd=ROOT, text=True).strip()
    return "http://" + port


def http(address, body=None, method=None, rabbit=False):
    headers = {"Content-Type": "application/json"}
    if rabbit:
        headers["Authorization"] = "Basic " + base64.b64encode(b"practice8:practice8").decode()
    request = urllib.request.Request(address, None if body is None else json.dumps(body).encode(), headers,
                                     method=method)
    with urllib.request.urlopen(request, timeout=35) as response:
        content = response.read()
    return json.loads(content) if content else None


def database(sql):
    result = subprocess.check_output(BASE + ["exec", "-T", "postgres", "psql", "-U", "practice8", "-d",
                                           "practice8", "-At", "-c", sql], cwd=ROOT, text=True)
    return json.loads(result)


def queues(rabbit):
    return [{key: row.get(key, 0) for key in ("name", "messages_ready", "messages_unacknowledged", "consumers")}
            for row in http(rabbit + "/api/queues", rabbit=True)]


def prepare():
    shutil.rmtree(OUT, ignore_errors=True)
    OUT.mkdir(parents=True, exist_ok=True)
    command(BASE + ["down", "-v", "--remove-orphans", "--timeout", "1"], "reset.log")
    command(["mvn", "-B", "-f", "services/pom.xml", "-pl", ",".join(["common"] + MODULES),
             "-am", "package", "-DskipTests"], "build.log")
    command(BASE + ["build", "--parallel"] + MODULES + ["dashboard"], "images-build.log", attempts=3)
    command(BASE + ["up", "-d", "--no-build", "--wait", "--wait-timeout", "480"], "startup.log")
    prometheus = url("prometheus", 9090)
    deadline = time.monotonic() + 30
    while True:
        targets = http(prometheus + "/api/v1/targets")
        if targets["data"]["activeTargets"] and all(target["health"] == "up" for target in targets["data"]["activeTargets"]):
            break
        if time.monotonic() >= deadline:
            raise RuntimeError("Prometheus targets did not become ready")
        threading.Event().wait(1)
    save("targets.json", targets)
    gateway = url("gateway")
    cards = []
    for _ in range(50):
        card = http(gateway + "/api/cards", {"bin": "400000", "cardholderName": "LOAD SMOKE",
                    "currencyCode": "643", "initialBalance": 20000000000,
                    "dailyLimit": 20000000000, "monthlyLimit": 100000000000})
        active = http(gateway + "/api/cards/" + card["pan"], {"status": "ACTIVE"}, "PATCH")
        if active["status"] != "ACTIVE":
            raise RuntimeError("Card was not activated")
        cards.append(active)
    save("cards.json", cards)
    save("endpoints.json", {service: url(service, port) for service, port in
                           [("gateway", 8080), ("terminal-simulator", 8080), ("load-observer", 8080),
                            ("grafana", 3000), ("prometheus", 9090), ("rabbitmq", 15672)]})


def measure(warmup_seconds):
    endpoints = json.loads((OUT / "endpoints.json").read_text())
    observer, terminal = endpoints["load-observer"], endpoints["terminal-simulator"]
    rabbit, prometheus = endpoints["rabbitmq"], endpoints["prometheus"]
    samples = []

    def sample(phase):
        samples.append({"at": time.time(), "phase": phase, "queues": queues(rabbit)})
        save("queues.json", samples)

    def phase(name):
        return http(observer + "/__observer/phase", {"phase": name})["at"]

    phase("warmup")
    http(terminal + "/api/simulator/terminal/start-continuous", {"tps": 5, "transactionType": "NORMAL"})
    warmup = time.monotonic()
    try:
        while time.monotonic() - warmup < warmup_seconds:
            sample("warmup")
            threading.Event().wait(min(5, max(0, warmup_seconds - (time.monotonic() - warmup))))
        start = phase("measure")
        start_clock = time.monotonic()
        while time.monotonic() - start_clock < 301:
            sample("measure")
            threading.Event().wait(min(5, max(0, 301 - (time.monotonic() - start_clock))))
        end = phase("drain")
    finally:
        http(terminal + "/api/simulator/terminal/stop", {}, "POST")
    rows = http(observer + "/__observer/results")
    save("requests.json", rows)
    measured = [row for row in rows if row["phase"] == "measure"]
    if not measured:
        raise RuntimeError("No transactions during measurement")
    expected = {(row["request"]["pan"], row["request"]["stan"], row["response"].get("rrn"))
                for row in measured if row["http_status"] == 200 and row["response"].get("status") in {"APPROVED", "DECLINED"}}
    tail_start = time.monotonic()
    while True:
        stored = database("SELECT coalesce(json_agg(t), '[]') FROM "
                          "(SELECT pan, stan, rrn, status, amount FROM transactions) t")
        received = {(row["pan"], row["stan"], row["rrn"]) for row in stored}
        backlog = queues(rabbit)
        if expected <= received and not any(row["messages_ready"] or row["messages_unacknowledged"]
                                           for row in backlog):
            break
        if time.monotonic() - tail_start >= 30:
            break
        threading.Event().wait(.1)
    tail_seconds = time.monotonic() - tail_start
    save("logger.json", stored)
    sample("drained")
    search = http(endpoints["gateway"] + "/api/transactions/search?" +
                  urllib.parse.urlencode({"pan": measured[-1]["request"]["pan"], "size": 100}))
    save("logger-search.json", search)
    queries = {
        "gateway_rps": 'sum(rate(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN"}[30s]))',
        "server_p95": 'histogram_quantile(0.95,sum by(le)(rate(http_server_requests_seconds_bucket{application="gateway",uri="UNKNOWN"}[30s])))',
        "client_rps": 'sum(rate(load_requests_total{phase="measure"}[30s]))',
        "client_p95": 'histogram_quantile(0.95,sum by(le)(rate(load_request_seconds_bucket{phase="measure"}[30s])))',
        "cpu": 'process_cpu_usage',
        "hikari_active": 'hikaricp_connections_active',
        "hikari_pending": 'hikaricp_connections_pending',
        "queue_ready": 'rabbitmq_queue_messages_ready',
        "queue_unacked": 'rabbitmq_queue_messages_unacked',
        "server_counts": 'http_server_requests_seconds_count{application="gateway"}',
    }
    metrics = {}
    for name, query in queries.items():
        params = urllib.parse.urlencode({"query": query, "start": start, "end": end, "step": 5})
        metrics[name] = http(prometheus + "/api/v1/query_range?" + params)
    for name, query in {
        "server_p95_measurement": 'histogram_quantile(0.95,sum by(le)(increase(http_server_requests_seconds_bucket{application="gateway",uri="UNKNOWN"}[300s])))',
        "gateway_rps_measurement": 'sum(increase(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN"}[300s]))/300',
    }.items():
        metrics[name] = http(prometheus + "/api/v1/query?" + urllib.parse.urlencode({"query": query, "time": end}))
    save("prometheus.json", metrics)
    durations = sorted(row["duration_seconds"] for row in measured)
    codes = Counter(row["responseCode"] for row in measured)
    summary = {"date_utc": datetime.now(timezone.utc).isoformat(), "target_rps": 5,
               "warmup_seconds": warmup_seconds, "start": start, "end": end, "measurement_seconds": end - start,
               "transactions": len(measured), "response_codes": dict(codes),
               "errors": len(measured) - codes["00"],
               "error_percent": 100 * (len(measured) - codes["00"]) / len(measured),
               "achieved_rps": len(measured) / (end - start),
               "client_p95_seconds": durations[math.ceil(len(durations) * .95) - 1],
               "client_max_seconds": durations[-1], "warmup_transactions": sum(row["phase"] == "warmup" for row in rows),
               "unique_stan": len({row["request"]["stan"] for row in measured}),
               "unique_stan_whole_session": len({row["request"]["stan"] for row in rows}),
               "session_transactions": len(rows), "logger_expected": len(expected),
               "logger_received": len(expected & received), "logger_missing": sorted(expected - received),
               "tail_check_seconds": tail_seconds, "final_queues": backlog}
    save("summary.json", summary)
    command(BASE + ["logs", "--no-color"], "containers.log")
    command(BASE + ["ps", "--all"], "status.txt")
    print(json.dumps(summary, indent=2), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("stage", choices=["prepare", "measure", "all"], default="all", nargs="?")
    parser.add_argument("--warmup-seconds", type=int, choices=[60, 120], default=120)
    args = parser.parse_args()
    if args.stage in ("prepare", "all"):
        prepare()
    if args.stage in ("measure", "all"):
        measure(args.warmup_seconds)
