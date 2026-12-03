#!/usr/bin/env python3
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ElementTree


ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "services/api-tests"
SERVICES = "common,gateway,switch,authorization,card-management,transaction-logger,terminal-simulator,merchant-acquirer,bin-lookup"
PORTS = {"gateway": 18080, "card-management": 18081, "switch": 18082,
         "authorization": 18083, "merchant-acquirer": 18084,
         "terminal-simulator": 18085, "transaction-logger": 18088,
         "gateway-limits": 18090, "bin-lookup": 18096}


def command(arguments, log=None, check=True):
    print("+ " + " ".join(map(str, arguments)), flush=True)
    if log:
        with Path(log).open("w") as output:
            result = subprocess.run(arguments, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT)
        if result.returncode:
            print(Path(log).read_text()[-18000:], flush=True)
    else:
        result = subprocess.run(arguments, cwd=ROOT)
    if check and result.returncode:
        raise subprocess.CalledProcessError(result.returncode, arguments)
    return result.returncode


def wait_ready(timeout=240):
    pending = dict(PORTS)
    deadline = time.monotonic() + timeout
    next_progress = time.monotonic()
    while pending and time.monotonic() < deadline:
        for service, port in list(pending.items()):
            path = "/actuator/health" if service == "bin-lookup" else "/health"
            try:
                with urllib.request.urlopen(f"http://localhost:{port}{path}", timeout=2) as response:
                    if response.status == 200:
                        del pending[service]
            except (OSError, urllib.error.URLError):
                pass
        if pending:
            if time.monotonic() >= next_progress:
                print("Ожидание HTTP: " + ", ".join(pending), flush=True)
                next_progress = time.monotonic() + 20
            time.sleep(1)
    if pending:
        raise RuntimeError("Не готовы сервисы: " + ", ".join(pending))


def diagnose(output):
    directory = output / "diagnostics"
    if directory.exists():
        shutil.rmtree(directory)
    directory.mkdir()
    reports = MODULE / "target/surefire-reports"
    if reports.exists():
        shutil.rmtree(reports)
    code = command(["mvn", "-B", "-f", "services/pom.xml", "-Papi-tests",
                    "-Dgroups=defect", "-Dapi.excludedGroups=", "test"], directory / "maven.log", check=False)
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for path in reports.glob("TEST-*.xml"):
        suite = ElementTree.parse(path).getroot()
        for counter in totals:
            totals[counter] += int(suite.get(counter, "0"))
    if reports.exists():
        shutil.copytree(reports, directory / "surefire-reports")
    (directory / "summary.json").write_text(json.dumps(totals, indent=2) + "\n")
    print("Диагностика известных расхождений: " + json.dumps(totals), flush=True)
    if not totals["tests"] or totals["errors"] or (code and not totals["failures"]):
        raise RuntimeError("Диагностика не завершилась корректно; см. " + str(directory))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--keep", action="store_true")
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--project", default="smp-api-tests")
    parser.add_argument("--test")
    parser.add_argument("--proofs", action="store_true")
    parser.add_argument("--diagnostics", action="store_true")
    args = parser.parse_args()
    if args.runs < 1:
        parser.error("--runs должен быть положительным")
    output = MODULE / "target/runs"
    output.mkdir(parents=True, exist_ok=True)
    compose = ["docker", "compose", "--env-file", "/dev/null", "-f", str(MODULE / "compose.yaml"), "-p", args.project]
    command(["docker", "info"], output / "docker-info.txt")
    for previous in output.glob("run-*"):
        if previous.is_dir():
            shutil.rmtree(previous)
    command(compose + ["down", "-v", "--remove-orphans"], output / "prepare.log")
    if not args.skip_build:
        command(["mvn", "-B", "-f", "services/pom.xml", "-pl", SERVICES,
                 "-am", "package", "-DskipTests"], output / "build.log")
    code = 0
    try:
        command(compose + ["up", "-d"], output / "compose-up.log")
        wait_ready()
        if args.proofs:
            command([sys.executable, str(ROOT / "scripts/prove-api-tests.py"), "--project", args.project],
                    output / "proofs.log")
            command(compose + ["up", "-d", "--no-deps", "--force-recreate", "gateway", "gateway-limits"],
                    output / "refresh-gateways.log")
            wait_ready()
        if args.diagnostics:
            diagnose(output)
        for number in range(1, args.runs + 1):
            request = urllib.request.Request("http://localhost:19000/reset", data=b"{}",
                                             headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(request, timeout=5) as response:
                json.load(response)
            run_dir = output / f"run-{number}"
            if run_dir.exists():
                shutil.rmtree(run_dir)
            run_dir.mkdir(exist_ok=True)
            reports = MODULE / "target/surefire-reports"
            if reports.exists():
                shutil.rmtree(reports)
            invocation = ["mvn", "-B", "-f", "services/pom.xml", "-Papi-tests", "verify"]
            if args.test:
                invocation.append("-Dtest=" + args.test)
            code = command(invocation, run_dir / "maven.log", check=False)
            for line in (run_dir / "maven.log").read_text().splitlines():
                if "Tests run:" in line or "BUILD SUCCESS" in line:
                    print(f"Прогон {number}: {line}", flush=True)
            if reports.exists():
                shutil.copytree(reports, run_dir / "surefire-reports", dirs_exist_ok=True)
            if code:
                break
    except (OSError, RuntimeError, subprocess.CalledProcessError, ElementTree.ParseError) as error:
        print(str(error), file=sys.stderr)
        code = 1
    finally:
        proofs = MODULE / "target/proofs"
        if args.proofs and proofs.exists():
            shutil.copytree(proofs, output / "proofs", dirs_exist_ok=True)
        command(compose + ["ps", "-a"], output / "containers.txt", check=False)
        command(compose + ["logs", "--no-color"], output / "compose.log", check=False)
        if not args.keep:
            cleanup = command(compose + ["down", "-v", "--remove-orphans"], output / "compose-down.log", check=False)
            if cleanup and not code:
                code = cleanup
    return code


if __name__ == "__main__":
    sys.exit(main())
