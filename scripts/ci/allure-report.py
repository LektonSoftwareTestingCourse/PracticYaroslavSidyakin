#!/usr/bin/env python3
import argparse
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import urllib.error
import urllib.parse
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[2]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, file, code, message, headers, new_url):
        return None


def github(path, redirect=True):
    headers = {"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"}
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request("https://api.github.com" + path, headers=headers)
    opener = urllib.request.build_opener() if redirect else urllib.request.build_opener(NoRedirect)
    return opener.open(request, timeout=45)


def previous_history(scope, destination):
    repo = os.environ.get("GITHUB_REPOSITORY")
    if not repo:
        return None
    branch = os.environ.get("GITHUB_HEAD_REF") or os.environ.get("GITHUB_REF_NAME")
    name = "allure-history-" + scope
    query = urllib.parse.urlencode({"name": name, "per_page": 100})
    with github(f"/repos/{repo}/actions/artifacts?{query}") as response:
        artifacts = json.load(response)["artifacts"]
    candidates = [item for item in artifacts if not item["expired"]
                  and str(item["workflow_run"]["id"]) != os.environ.get("GITHUB_RUN_ID")
                  and item["workflow_run"].get("head_branch") == branch]
    if not candidates:
        print("No previous history for " + scope)
        return None
    selected = max(candidates, key=lambda item: item["created_at"])
    path = f"/repos/{repo}/actions/artifacts/{selected['id']}/zip"
    try:
        response = github(path, redirect=False)
        content = response.read()
    except urllib.error.HTTPError as error:
        if error.code != 302:
            raise
        location = error.headers["Location"]
        if urllib.parse.urlparse(location).scheme != "https":
            raise RuntimeError("Unexpected artifact download URL")
        with urllib.request.urlopen(location, timeout=60) as response:
            content = response.read()
    destination.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(content)) as archive:
        for item in archive.infolist():
            path = PurePosixPath(item.filename)
            if path.is_absolute() or ".." in path.parts:
                raise RuntimeError("Invalid artifact path")
            if not item.is_dir():
                target = destination / path.name
                target.write_bytes(archive.read(item))
    (destination.parent / "history-source.json").write_text(json.dumps({
        "artifact_id": selected["id"], "run_id": selected["workflow_run"]["id"], "branch": branch}, indent=2) + "\n")
    print("Restored history from run " + str(selected["workflow_run"]["id"]))
    return destination


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--scope", required=True)
    parser.add_argument("--results", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--previous-history", type=Path)
    parser.add_argument("--local-order", type=int, default=1)
    args = parser.parse_args()
    results, output = args.results.resolve(), args.output.resolve()
    if not list(results.glob("*-result.json")):
        raise RuntimeError("No Allure test results: " + str(results))
    history = args.previous_history or previous_history(args.scope, output.parent / "previous-allure-history")
    if history and history.exists():
        shutil.rmtree(results / "history", ignore_errors=True)
        shutil.copytree(history, results / "history")
    run_id = os.environ.get("GITHUB_RUN_ID")
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    run_url = f"https://github.com/{repo}/actions/runs/{run_id}" if run_id else ""
    order = int(os.environ.get("GITHUB_RUN_NUMBER", str(args.local_order)))
    executor = {"name": "GitHub Actions" if run_id else "Local verification", "type": "github" if run_id else "local",
                "buildName": args.scope + " / " + (str(run_id) if run_id else "local-" + str(order)),
                "buildOrder": order, "buildUrl": run_url, "reportUrl": run_url}
    (results / "executor.json").write_text(json.dumps(executor, indent=2) + "\n")
    command = ["mvn", "-B", "-N", "-f", str(ROOT / "services/pom.xml"),
               "io.qameta.allure:allure-maven:2.12.0:report", "-DallureResultsDirectory=" + str(results),
               "-DallureReportDirectory=" + str(output)]
    for key, value in {"allureExecutorName": executor["name"], "allureExecutorType": executor["type"],
                       "allureBuildName": executor["buildName"], "allureBuildOrder": order,
                       "allureBuildUrl": run_url}.items():
        command.append("-D" + key + "=" + str(value))
    subprocess.run(command, cwd=ROOT, check=True)
    trend = output / "history/history-trend.json"
    if not trend.exists():
        raise RuntimeError("Allure history was not generated")
    print("Allure report: " + str(output))
    print("History points: " + str(len(json.loads(trend.read_text()))))


if __name__ == "__main__":
    main()
