#!/usr/bin/env python3
import argparse
import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ElementTree


ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "services/api-tests"
REPORTS = MODULE / "target/surefire-reports"
OUTPUT = MODULE / "target/proofs"
TARGETS = {
    "auth-code-format": "AuthorizationApiTest#shouldApproveValidAuthorization",
    "success-code": "GatewayApiTest#shouldMakeApprovedTransactionSearchableWhenSubmittedThroughGateway",
    "logger-dedup": "LoggerApiTest#shouldReturnExistingTransactionWhenIdenticalMessageIsDeliveredAgain",
}
PORTS = {"authorization": 18083, "transaction-logger": 18088}


def command(arguments, log, cwd=ROOT, timeout=600):
    arguments = list(map(str, arguments))
    print("+ " + " ".join(arguments), flush=True)
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open("w", encoding="utf-8") as output:
        result = subprocess.run(arguments, cwd=cwd, stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
    return result.returncode


def require_success(arguments, log, cwd=ROOT, timeout=600):
    code = command(arguments, log, cwd, timeout)
    if code != 0:
        raise RuntimeError(f"Command returned {code}; see {log}")


def load_mutations():
    sys.dont_write_bytecode = True
    path = MODULE / "fixtures/mutate.py"
    specification = importlib.util.spec_from_file_location("api_test_mutations", path)
    module = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(module)
    return module


def copy_sources(destination):
    services = destination / "services"
    services.mkdir()
    for filename in ("pom.xml", "checkstyle.xml"):
        shutil.copy2(ROOT / "services" / filename, services / filename)
    for name in ("common", "authorization", "transaction-logger"):
        source = ROOT / "services" / name
        target = services / name
        target.mkdir()
        shutil.copy2(source / "pom.xml", target / "pom.xml")
        shutil.copytree(source / "src", target / "src",
                        ignore=shutil.ignore_patterns("target", "node_modules", ".git", "__pycache__"))


def reset_faults():
    request = urllib.request.Request("http://localhost:19000/reset", data=b"{}",
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=5) as response:
        if response.status != 200:
            raise RuntimeError("Fault proxy reset failed")


def wait_ready(service, timeout=180):
    deadline = time.monotonic() + timeout
    url = f"http://localhost:{PORTS[service]}/health"
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(1)
    raise RuntimeError(f"Service {service} did not become healthy within {timeout}s")


def read_results(selector):
    reports = sorted(REPORTS.glob("TEST-*.xml"))
    if not reports:
        raise RuntimeError("Surefire XML is missing; a build error is not proof of a failing assertion")
    expected_class, expected_method = selector.split("#", 1)
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    testcases = []
    for path in reports:
        suite = ElementTree.parse(path).getroot()
        for counter in totals:
            totals[counter] += int(suite.attrib.get(counter, "0"))
        for testcase in suite.findall("testcase"):
            classname = testcase.attrib.get("classname", "")
            name = testcase.attrib.get("name", "")
            if classname.rsplit(".", 1)[-1] != expected_class or name != expected_method:
                raise RuntimeError(f"Unexpected test in proof report: {classname}#{name}")
            testcases.append({"class": classname, "name": name})
    if totals["tests"] != 1 or len(testcases) != 1 or totals["skipped"] != 0:
        raise RuntimeError(f"Proof must execute exactly one non-skipped test, got {totals}")
    return {**totals, "testcases": testcases}


def run_target(selector, directory):
    directory.mkdir(parents=True, exist_ok=True)
    if REPORTS.exists():
        shutil.rmtree(REPORTS)
    code = command(["mvn", "-B", "-f", "services/pom.xml", "-Papi-tests",
                    "-Dtest=" + selector, "test"], directory / "maven.log", timeout=300)
    if REPORTS.exists():
        shutil.copytree(REPORTS, directory / "surefire-reports", dirs_exist_ok=True)
    return {"exitCode": code, **read_results(selector)}


def require_red(result):
    if result["exitCode"] == 0 or result["failures"] < 1 or result["errors"] != 0:
        raise RuntimeError(f"Mutant must fail an assertion with zero execution errors, got {result}")


def require_green(result):
    if result["exitCode"] != 0 or result["failures"] != 0 or result["errors"] != 0:
        raise RuntimeError(f"Original service did not pass the same test, got {result}")


def save_service_log(compose, service, log):
    try:
        command(compose + ["logs", "--no-color", service], log, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as error:
        log.write_text(str(error) + "\n", encoding="utf-8")


def prove(mutation_id, mutations, compose):
    directory = OUTPUT / mutation_id
    if directory.exists():
        shutil.rmtree(directory)
    directory.mkdir(parents=True, exist_ok=True)
    selector = TARGETS[mutation_id]
    definition = mutations.MUTATIONS[mutation_id]
    service = definition["service"]
    result = {"mutation": mutation_id, "service": service, "test": selector, "success": False}
    with tempfile.TemporaryDirectory(prefix="mutation-build-", dir=MODULE / "target") as temporary:
        copied_root = Path(temporary)
        try:
            copy_sources(copied_root)
            mutations.mutate(copied_root, mutation_id)
            require_success(["mvn", "-B", "-f", "services/pom.xml", "-P" + definition["profile"],
                             "package", "-DskipTests"], directory / "build.log", cwd=copied_root, timeout=900)
            jars = sorted((copied_root / "services" / service / "target").glob(service + "-*.jar"))
            if len(jars) != 1:
                raise RuntimeError(f"Expected one runnable {service} jar, found {len(jars)}")
            override = copied_root / "mutant-compose.json"
            override.write_text(json.dumps({"services": {service: {"volumes": [{
                "type": "bind", "source": str(jars[0]), "target": "/app/service.jar", "read_only": True,
            }]}}}), encoding="utf-8")
            reset_faults()
            require_success(compose + ["-f", override, "up", "-d", "--no-deps", "--force-recreate", service],
                            directory / "mutant-up.log", timeout=120)
            wait_ready(service)
            result["red"] = run_target(selector, directory / "red")
            require_red(result["red"])
        except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired, ElementTree.ParseError) as error:
            result["error"] = str(error)
        finally:
            save_service_log(compose, service, directory / "mutant-service.log")
            try:
                reset_faults()
            except (OSError, RuntimeError) as error:
                result["resetWarning"] = str(error)
            try:
                require_success(compose + ["up", "-d", "--no-deps", "--force-recreate", service],
                                directory / "restore.log", timeout=120)
                wait_ready(service)
                reset_faults()
                result["green"] = run_target(selector, directory / "green")
                require_green(result["green"])
                result["restored"] = True
            except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired, ElementTree.ParseError) as error:
                result["restoreError"] = str(error)
                result["restored"] = False
            save_service_log(compose, service, directory / "restored-service.log")
    result["success"] = "error" not in result and result.get("restored", False)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", default="smp-api-tests")
    arguments = parser.parse_args()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    compose = ["docker", "compose", "--env-file", "/dev/null", "-f", str(MODULE / "compose.yaml"),
               "-p", arguments.project]
    summary = {"project": arguments.project, "success": False, "proofs": []}
    summary_file = OUTPUT / "summary.json"
    try:
        mutations = load_mutations()
        for mutation_id, selector in TARGETS.items():
            classname, method = selector.split("#", 1)
            path = MODULE / "src/test/java/com/processing/apitests" / (classname + ".java")
            if not path.is_file() or "void " + method + "(" not in path.read_text(encoding="utf-8"):
                raise RuntimeError(f"Required proof test is missing: {selector}")
            result = prove(mutation_id, mutations, compose)
            summary["proofs"].append(result)
            summary_file.write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
            if not result["success"]:
                break
        summary["success"] = len(summary["proofs"]) == len(TARGETS) and all(
            proof["success"] for proof in summary["proofs"])
    except (OSError, RuntimeError, ValueError) as error:
        summary["error"] = str(error)
    finally:
        summary_file.write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(json.dumps(summary, indent=2, ensure_ascii=False), flush=True)
    return 0 if summary["success"] else 1


if __name__ == "__main__":
    sys.exit(main())
