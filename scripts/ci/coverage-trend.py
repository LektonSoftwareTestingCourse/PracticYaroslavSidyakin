#!/usr/bin/env python3
import argparse
import importlib.util
import io
import json
import os
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

spec = importlib.util.spec_from_file_location("allure_report", Path(__file__).with_name("allure-report.py"))
api = importlib.util.module_from_spec(spec)
spec.loader.exec_module(api)
MODULES = ("gateway", "switch", "authorization", "card-management")


def download(repo, artifact):
    try:
        with api.github(f"/repos/{repo}/actions/artifacts/{artifact['id']}/zip", redirect=False) as response:
            content = response.read()
    except urllib.error.HTTPError as error:
        if error.code != 302:
            raise
        address = error.headers["Location"]
        if urllib.parse.urlparse(address).scheme != "https":
            raise RuntimeError("Unexpected download URL")
        with urllib.request.urlopen(address, timeout=60) as response:
            content = response.read()
    with zipfile.ZipFile(io.BytesIO(content)) as archive:
        paths = [name for name in archive.namelist() if name.endswith("jacoco.xml")]
        if len(paths) != 1:
            raise RuntimeError("Expected one JaCoCo XML in " + artifact["name"])
        root = ET.fromstring(archive.read(paths[0]))
    branch = root.find("counter[@type='BRANCH']")
    if branch is None:
        raise RuntimeError("Module-level BRANCH counter is absent")
    covered, missed = int(branch.attrib["covered"]), int(branch.attrib["missed"])
    return {"covered": covered, "missed": missed, "percent": 100 * covered / (covered + missed),
            "artifact_id": artifact["id"]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    repo = os.environ["GITHUB_REPOSITORY"]
    branch = os.environ.get("GITHUB_HEAD_REF") or os.environ["GITHUB_REF_NAME"]
    groups = {}
    for module in MODULES:
        query = urllib.parse.urlencode({"name": "jacoco-report-" + module, "per_page": 100})
        with api.github(f"/repos/{repo}/actions/artifacts?{query}") as response:
            artifacts = json.load(response)["artifacts"]
        for artifact in artifacts:
            run = artifact["workflow_run"]
            if not artifact["expired"] and run.get("head_branch") == branch:
                groups.setdefault(run["id"], {})[module] = artifact
    complete = sorted((run for run, modules in groups.items() if len(modules) == len(MODULES)), reverse=True)[:3]
    rows = []
    for run in reversed(complete):
        rows.append({"run_id": run, "url": f"https://github.com/{repo}/actions/runs/{run}",
                     "modules": {module: download(repo, groups[run][module]) for module in MODULES}})
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / "coverage-trend.json").write_text(json.dumps(rows, indent=2) + "\n")
    lines = ["| CI run | Gateway | Switch | Authorization | Cards |", "|---|---:|---:|---:|---:|"]
    for row in rows:
        values = [f"{row['modules'][module]['percent']:.2f}%" for module in MODULES]
        lines.append("| [" + str(row["run_id"]) + "](" + row["url"] + ") | " + " | ".join(values) + " |")
    lines += ["", f"Complete CI runs available: {len(rows)}/3."]
    (args.output / "coverage-trend.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as output:
            output.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
