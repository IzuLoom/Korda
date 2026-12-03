"""Verify the actual jobs of this CI run against its Git diff plan."""

import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from urllib.parse import unquote_plus

from products import PRODUCT_ID


MERGE_EVENTS = {"pull_request", "merge_group"}
GATE = "CI / Verification"


class Pending(Exception):
    """GitHub has not yet reported a required result."""


def selection(plan, key):
    names = plan[key]
    if (not isinstance(names, list)
            or not all(isinstance(n, str) and re.fullmatch(PRODUCT_ID, n) for n in names)
            or len(names) != len(set(names))):
        raise ValueError(f"Invalid {key} in CI plan")
    return names


def expected_jobs(event, needs):
    if needs["plan"]["result"] != "success":
        raise ValueError("CI planning did not succeed")
    plan = json.loads(needs["plan"]["outputs"]["plan"])
    modules = selection(plan, "modules")
    products = selection(plan, "products")
    if (bool(modules) != bool(products) or not isinstance(plan["versions"], dict)
            or set(plan["versions"]) != set(modules)):
        raise ValueError("Inconsistent module and product selection")
    rehearse = event in MERGE_EVENTS and bool(products)
    required_groups = {"plan": True, "build": bool(modules), "rehearse": rehearse, "security": True}
    for group, required in required_groups.items():
        expected = "success" if required else "skipped"
        if needs[group]["result"] != expected:
            raise ValueError(f"{group}: expected {expected}, got {needs[group]['result']}")

    required = {"Plan module checks", "security / Secret scan"}
    allowed_skips = set()
    if event == "pull_request":
        required.add("security / Dependency review")
    else:
        allowed_skips.add("security / Dependency review")
    if modules:
        required.update(f"Build {name} / build" for name in modules)
        required.update(f"security / CodeQL ({lang})" for lang in ("actions", "java-kotlin", "python"))
    else:
        allowed_skips.update(("Build ${{ matrix.module }}", "security / CodeQL (${{ matrix.language }})"))
    if rehearse:
        required.update(f"Rehearse {name} release / build" for name in products)
    else:
        allowed_skips.add("Rehearse ${{ matrix.product }} release")
    return required, allowed_skips, event == "pull_request" and bool(modules)


def verify_jobs(jobs, required, allowed_skips, gate_name):
    seen = set()
    for job in jobs:
        name = job["name"]
        if name == gate_name:
            continue
        if name in seen:
            raise ValueError(f"Ambiguous job name: {name}")
        seen.add(name)
        if job["status"] != "completed":
            raise Pending(f"Waiting for {name}")
        expected = "skipped" if name in allowed_skips else "success"
        if job["conclusion"] != expected:
            raise ValueError(f"{name}: expected {expected}, got {job['conclusion']}")
    missing = required - seen
    if missing:
        raise Pending(f"Missing planned jobs: {', '.join(sorted(missing))}")


def latest_jobs(jobs, attempt):
    """Keep the last execution of each job up to the current attempt."""
    latest = {}
    for job in jobs:
        revision = job["run_attempt"]
        if revision <= attempt:
            latest[job["name"]] = max(latest.get(job["name"], 0), revision)
    return [job for job in jobs if job["run_attempt"] == latest.get(job["name"])]


def api_rows(endpoint, key):
    data = subprocess.check_output(["gh", "api", "--paginate", "--slurp", endpoint], text=True)
    return [row for page in json.loads(data) for row in page[key]]


def verify_codeql(checks, number):
    # The code-scanning app can publish different verdicts for PRs with the
    # same head SHA. Its summary links to the specific PR even when the Checks
    # API omits pull_requests (for example, for a fork or protected branch).
    # Examine the newest verdict first. An unfinished, unassigned check may
    # belong to this PR and must not be masked by an older successful verdict.
    for check in sorted(checks, key=lambda item: item["id"], reverse=True):
        if check["name"] != "CodeQL" or check["app"]["slug"] != "github-advanced-security":
            continue
        numbers = {pr["number"] for pr in check["pull_requests"]}
        summary = unquote_plus(check["output"]["summary"] or "")
        numbers.update(int(value) for value in re.findall(r"/security/code-scanning\?query=pr:(\d+)\b", summary))
        if numbers and number not in numbers:
            continue
        if check["status"] != "completed" or not numbers:
            raise Pending("Waiting for a completed CodeQL verdict attributed to this pull request")
        break
    else:
        raise Pending("Waiting for the CodeQL verdict for this pull request")
    if check["conclusion"] != "success":
        raise ValueError(f"CodeQL verdict: {check['conclusion']} ({check['details_url']})")


def main():
    event = os.environ["GITHUB_EVENT_NAME"]
    required, skips, check_codeql = expected_jobs(event, json.loads(os.environ["NEEDS"]))
    gate_name = GATE if event in MERGE_EVENTS else "Branch verification"
    repo = "repos/" + os.environ["GITHUB_REPOSITORY"]
    run = os.environ["GITHUB_RUN_ID"]
    attempt = int(os.environ["GITHUB_RUN_ATTEMPT"])
    # A failed-jobs-only rerun keeps successful results from earlier attempts.
    jobs_url = f"{repo}/actions/runs/{run}/jobs?filter=all&per_page=100"
    if check_codeql:
        pr = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())["pull_request"]
        checks_url = f"{repo}/commits/{pr['head']['sha']}/check-runs?check_name=CodeQL&filter=all&per_page=100"
    deadline = time.monotonic() + 150
    while True:
        try:
            jobs = latest_jobs(api_rows(jobs_url, "jobs"), attempt)
            verify_jobs(jobs, required, skips, gate_name)
            if check_codeql:
                verify_codeql(api_rows(checks_url, "check_runs"), pr["number"])
            break
        except Pending as exc:
            if time.monotonic() >= deadline:
                raise ValueError(str(exc)) from exc
            print(str(exc), flush=True)
            time.sleep(5)
    print("Verified " + ", ".join(sorted(required)) + (" and the PR CodeQL verdict." if check_codeql else "."))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(f"CI verification failed: {error}")
