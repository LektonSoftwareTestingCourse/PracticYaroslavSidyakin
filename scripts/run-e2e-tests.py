#!/usr/bin/env python3
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RESULTS = ROOT / "services" / "target" / "practice-7"
MODULES = ["gateway", "card-management", "switch", "authorization", "transaction-logger", "bin-lookup",
           "notification-service", "merchant-acquirer"]
SERVICES = ["postgres", "rabbitmq"] + MODULES
BASE = ["docker", "compose", "--env-file", "services/e2e-tests/stack.env", "-p", "practice7",
        "-f", "docker-compose.yaml", "-f", "services/e2e-tests/docker-compose.e2e.yml"]


def run(command, log, env):
    print("+ " + " ".join(command), flush=True)
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open("w") as output:
        process = subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.PIPE,
                                   stderr=subprocess.STDOUT, text=True)
        for line in process.stdout:
            output.write(line)
            output.flush()
            if any(marker in line for marker in ("[ERROR]", "Tests run:", "BUILD SUCCESS", "BUILD FAILURE")):
                print(line, end="", flush=True)
    return process.wait()


def checked(command, log, env):
    if run(command, log, env):
        raise RuntimeError("Command failed: " + " ".join(command))


def port(compose, service, internal, env):
    address = subprocess.check_output(compose + ["port", service, str(internal)], cwd=ROOT, env=env, text=True).strip()
    return address.rsplit(":", 1)[1]


def archive(compose, destination, env):
    destination.mkdir(parents=True, exist_ok=True)
    for command, name in [(["logs", "--no-color"], "containers.log"), (["ps", "--all"], "compose-status.txt"),
                          (["images", "--format", "json"], "images.json")]:
        run(compose + command, destination / name, env)


def test(compose, destination, env, bugs=False, reverse=False):
    reports = ROOT / "services/e2e-tests/target/surefire-reports"
    shutil.rmtree(reports, ignore_errors=True)
    allure = ROOT / "services/e2e-tests/target/allure-results"
    shutil.rmtree(allure, ignore_errors=True)
    current = env.copy()
    current.update({"E2E_GATEWAY_URL": "http://127.0.0.1:" + port(compose, "gateway", 8080, env),
                    "E2E_NOTIFICATION_URL": "http://127.0.0.1:" + port(compose, "notification-service", 8080, env),
                    "E2E_DB_URL": "jdbc:postgresql://127.0.0.1:" + port(compose, "postgres", 5432, env) + "/practice7",
                    "E2E_EVIDENCE_DIR": str(destination / "evidence"), "E2E_REPOSITORY": str(ROOT),
                    "E2E_BUGS": str(bugs).lower(), "E2E_REVERSE_ORDER": str(reverse).lower()})
    result = run(["mvn", "-B", "-f", "services/pom.xml", "-Pe2e-tests", "verify"], destination / "maven.log", current)
    if reports.exists():
        shutil.copytree(reports, destination / "surefire-reports", dirs_exist_ok=True)
    if allure.exists():
        shutil.copytree(allure, destination / "allure-results", dirs_exist_ok=True)
    archive(compose, destination, env)
    xml = destination / "surefire-reports/TEST-com.processing.e2e.practice7.TransactionE2eTest.xml"
    if not xml.exists():
        raise RuntimeError("Missing E2E XML: " + str(xml))
    suite = ET.parse(xml).getroot()
    summary = {key: int(suite.attrib.get(key, "0")) for key in ("tests", "failures", "errors", "skipped")}
    (destination / "summary.txt").write_text(str(summary) + "\nreverse_order=" + str(reverse) + "\n")
    if summary["tests"] != 5 or summary["skipped"] or summary["errors"]:
        raise RuntimeError("Incomplete E2E run: " + str(summary))
    if bugs:
        if result == 0 or summary["failures"] < 1:
            raise RuntimeError("Bug build did not expose a failing scenario: " + str(summary))
    elif result or summary["failures"]:
        raise RuntimeError("Normal build failed: " + str(summary))
    return summary


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--acceptance", action="store_true")
    args = parser.parse_args()
    env = os.environ.copy()
    env["COMPOSE_PARALLEL_LIMIT"] = "2"
    subprocess.run(["docker", "info"], env=env, check=True, stdout=subprocess.DEVNULL)
    shutil.rmtree(RESULTS, ignore_errors=True)
    RESULTS.mkdir(parents=True)
    compose = BASE
    try:
        checked(compose + ["down", "-v", "--remove-orphans", "--timeout", "1"], RESULTS / "initial-cleanup.log", env)
        build = ["mvn", "-B", "-f", "services/pom.xml", "-pl", ",".join(["common"] + MODULES),
                 "-am", "package", "-DskipTests"]
        if run(build, RESULTS / "build.log", env):
            raise RuntimeError("Application build failed")
        if run(compose + ["build"] + MODULES, RESULTS / "images-build.log", env):
            raise RuntimeError("Image build failed")
        if run(compose + ["up", "-d", "--no-build", "--wait", "--wait-timeout", "240"] + SERVICES,
               RESULTS / "normal-up.log", env):
            raise RuntimeError("Stack startup failed")
        test(compose, RESULTS / "normal-1", env)
        test(compose, RESULTS / "normal-2", env, reverse=True)
        if args.acceptance:
            checked(compose + ["down", "-v", "--timeout", "1"], RESULTS / "normal-down.log", env)
            compose = BASE + ["-f", "docker-compose.practice-7-bugs.yml"]
            for module in ["authorization", "card-management", "switch"]:
                image = f"ghcr.io/lektonsoftwaretestingcourse/smp-{module}:practice-7-bugs"
                if run(["docker", "pull", image], RESULTS / f"pull-{module}.log", env):
                    raise RuntimeError("Cannot pull " + image)
            if run(compose + ["up", "-d", "--no-build", "--wait", "--wait-timeout", "240"] + SERVICES,
                   RESULTS / "bugs-up.log", env):
                raise RuntimeError("Bug stack startup failed")
            test(compose, RESULTS / "bugs-1", env, bugs=True)
            test(compose, RESULTS / "bugs-2", env, bugs=True, reverse=True)
            checked(compose + ["down", "-v", "--timeout", "1"], RESULTS / "bugs-down.log", env)
            compose = BASE
            if run(compose + ["up", "-d", "--no-build", "--wait", "--wait-timeout", "240"] + SERVICES,
                   RESULTS / "recovery-up.log", env):
                raise RuntimeError("Recovery stack startup failed")
            test(compose, RESULTS / "recovery", env)
        print("E2E checks complete: " + str(RESULTS))
        return 0
    finally:
        archive(compose, RESULTS / "final-state", env)
        checked(compose + ["down", "-v", "--remove-orphans", "--timeout", "1"], RESULTS / "cleanup.log", env)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
