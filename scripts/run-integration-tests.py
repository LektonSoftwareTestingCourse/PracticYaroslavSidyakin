#!/usr/bin/env python3
import os
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SERVICES = ROOT / "services"
RESULTS = SERVICES / "target" / "integration-tests"
REQUIRED = {
    "card-management": ("CardRepositoryIT", 3),
    "authorization": ("LimitUsageRepositoryIT", 4),
    "transaction-logger": ("TransactionLogListenerIT", 1),
    "switch": ("TransactionFlowIT", 1),
}


def run(command, log, env):
    print("+ " + " ".join(command), flush=True)
    with log.open("w") as output:
        process = subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.PIPE,
                                   stderr=subprocess.STDOUT, text=True)
        for line in process.stdout:
            output.write(line)
            output.flush()
            if any(marker in line for marker in ("[ERROR]", "Tests run:", "BUILD SUCCESS", "BUILD FAILURE")):
                print(line, end="", flush=True)
    return process.wait()


def archive(destination):
    for module in REQUIRED:
        target = SERVICES / module / "target"
        for folder in ("failsafe-reports", "container-logs"):
            source = target / folder
            if source.exists():
                shutil.copytree(source, destination / module / folder, dirs_exist_ok=True)


def check_reports():
    counts = {}
    for module, (test_class, expected) in REQUIRED.items():
        paths = list((SERVICES / module / "target" / "failsafe-reports").glob(f"TEST-*.{test_class}.xml"))
        if len(paths) != 1:
            raise RuntimeError(f"Missing or ambiguous report: {test_class}")
        suite = ET.parse(paths[0]).getroot()
        counts[test_class] = int(suite.attrib["tests"])
        if counts[test_class] != expected or any(int(suite.attrib.get(key, 0)) for key in
                                                 ("errors", "failures", "skipped")):
            raise RuntimeError(f"Incomplete or failed suite: {test_class}: {suite.attrib}")
    return counts


def main():
    env = os.environ.copy()
    if not env.get("DOCKER_HOST"):
        env["DOCKER_HOST"] = subprocess.check_output(
            ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], text=True).strip()
    if ".colima/" in env["DOCKER_HOST"]:
        env.setdefault("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
    subprocess.run(["docker", "info"], env=env, check=True, stdout=subprocess.DEVNULL)
    shutil.rmtree(RESULTS, ignore_errors=True)
    RESULTS.mkdir(parents=True)
    maven = ["mvn", "-B", "-f", str(SERVICES / "pom.xml")]
    build = run(maven + ["-pl", "common,card-management,authorization,transaction-logger,switch", "-am",
                         "package", "-DskipTests"], RESULTS / "build.log", env)
    if build:
        return build
    for number in (1, 2):
        destination = RESULTS / f"run-{number}"
        destination.mkdir()
        for module in REQUIRED:
            for folder in ("failsafe-reports", "container-logs"):
                shutil.rmtree(SERVICES / module / "target" / folder, ignore_errors=True)
        result = run(maven + ["-Pintegration-tests", "verify"], destination / "maven.log", env)
        archive(destination)
        if result:
            return result
        counts = check_reports()
        (destination / "summary.txt").write_text("\n".join(f"{name}: {count}, failures=0, errors=0, skipped=0"
                                                        for name, count in counts.items()) + "\n")
    print(f"Both integration runs passed. Reports: {RESULTS}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
