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
from plan import plan_checks
from registry import CHECKS, MACHINES, RETIRED_JAVA_CONFIGURATION, jobs_for, lanes_for, product_jobs
from run import github_bounds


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
    if plan["schema_version"] != 1 or plan["event"] != event:
        raise ValueError("Unexpected CI plan schema or event")
    lanes = plan["lanes"]
    names = {lane["check"] for lane in lanes}
    if names - CHECKS.keys() or lanes != lanes_for(names):
        raise ValueError("Duplicate, missing or noncanonical machine/check lane")
    if plan["product_jobs"] != product_jobs(lanes):
        raise ValueError("Product jobs differ from the scheduled component checks")
    machines = {lane["machine"]: MACHINES[lane["machine"]] for lane in lanes}
    if plan["machine_requirements"] != machines:
        raise ValueError("Machine prerequisites differ from the canonical registry")
    affected = plan["affected_checks"]
    deferred = plan["deferred"]
    if (not isinstance(deferred, dict) or len(affected) != len(set(affected))
            or set(affected) != names | deferred.keys() or names & deferred.keys()
            or set(affected) - CHECKS.keys()):
        raise ValueError("Incomplete or inconsistent affected-check disposition")
    languages = plan["codeql_languages"]
    if (not isinstance(languages, list) or len(languages) != len(set(languages))
            or set(languages) - {"actions", "python", "java-kotlin"}):
        raise ValueError("Invalid CodeQL language plan")
    retirements = plan["codeql_retirements"]
    if retirements not in ([], [RETIRED_JAVA_CONFIGURATION]):
        raise ValueError("Invalid retired CodeQL configuration plan")
    if retirements and languages != ["actions", "python"]:
        raise ValueError("Retired Java configuration requires successful active Actions and Python analyses")
    rehearsal = plan["release_rehearsal"]
    if type(rehearsal) is not bool:
        raise ValueError("Invalid release rehearsal selection")
    declared = jobs_for(event, lanes, languages, release_rehearsal=rehearsal)
    if plan["job_plan"] != declared:
        raise ValueError("The declared jobs differ from the canonical lane plan")
    if set(needs) != set(declared["groups"]):
        raise ValueError("Workflow groups differ from the declared lane plan")
    for name, expected in declared["groups"].items():
        if needs[name]["result"] != expected:
            raise ValueError(f"{name}: expected {expected}, got {needs[name]['result']}")
    return set(declared["required"]), set(declared["allowed_skips"]), event == "pull_request" and bool(languages)


def verify_event_plan(needs):
    """Recompute applicability from the raw event and the actual checkout.

    Job output cannot authorize a retired configuration. Read both committed
    trees and exact metadata blobs again, including the before-tree bootstrap
    guard, and require the whole declared plan to match this independent result.
    """
    event, base, head, target = github_bounds()
    actual = plan_checks(base, head, event=event, target=target, checkout="HEAD")
    if json.loads(needs["plan"]["outputs"]["plan"]) != actual:
        raise ValueError("The declared CI plan differs from the independently verified Git event plan")
    return actual


def verify_jobs(jobs, required, allowed_skips, gate_name):
    seen = set()
    for job in jobs:
        name = job["name"]
        if name == gate_name:
            continue
        if name not in required | allowed_skips:
            raise ValueError(f"Undeclared or stale job name: {name}")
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


def retired_java_output(output, number, repository):
    # This is the complete observed missing-configuration-only provider output.
    # The former high-alert verdict used the same title but a different summary;
    # title/category substring matching would have accepted that unsafe result.
    summary = (
        "**Warning**: Code scanning cannot determine the alerts introduced by this pull request, "
        "because 1 configuration present on `refs/heads/mxc` was not found:\n\n"
        "### Actions workflow (`ci.yml`)\n\n"
        "* :question:&nbsp;&nbsp;`korda/java-kotlin`\n\n\n"
        f"[View all branch alerts](/{repository}/security/code-scanning?query=pr%3A{number}+tool%3ACodeQL+is%3Aopen)."
    )
    return (output.get("title") == "1 configuration not found"
            and output.get("summary") == summary
            and "text" in output and output["text"] is None
            and type(output.get("annotations_count")) is int and output["annotations_count"] == 0)


def verify_codeql(checks, number, *, head, repository, retirements=()):
    # The code-scanning app can publish different verdicts for PRs with the
    # same head SHA. Its summary links to the specific PR even when the Checks
    # API omits pull_requests (for example, for a fork or protected branch).
    # Examine the newest verdict first. An unfinished, unassigned check may
    # belong to this PR and must not be masked by an older successful verdict.
    for check in sorted(checks, key=lambda item: item["id"], reverse=True):
        provider = check["app"]
        if (check["name"] != "CodeQL" or provider.get("slug") != "github-advanced-security"
                or provider.get("id") != 57789 or provider.get("owner", {}).get("login") != "github"):
            continue
        numbers = {pr["number"] for pr in check["pull_requests"]}
        summary = unquote_plus(check["output"]["summary"] or "")
        numbers.update(int(value) for value in re.findall(r"/security/code-scanning\?query=pr:(\d+)\b", summary))
        if numbers and number not in numbers:
            continue
        if check["head_sha"] != head:
            raise ValueError("The CodeQL verdict does not match the immutable event head")
        if check["status"] != "completed" or not numbers:
            raise Pending("Waiting for a completed CodeQL verdict attributed to this pull request")
        if numbers != {number}:
            raise ValueError("The CodeQL verdict is ambiguously attributed to multiple pull requests")
        break
    else:
        raise Pending("Waiting for the CodeQL verdict for this pull request")
    if check["conclusion"] == "success":
        return
    if (check["conclusion"] == "neutral" and list(retirements) == [RETIRED_JAVA_CONFIGURATION]
            and retired_java_output(check["output"], number, repository)):
        print("CodeQL retired configuration: korda/java-kotlin; Java analysis was not run. "
              "The independently verified metadata-only bootstrap and the provider's sole missing-configuration disposition match.")
        return
    raise ValueError(f"CodeQL verdict: {check['conclusion']} ({check['details_url']})")


def main():
    event = os.environ["GITHUB_EVENT_NAME"]
    needs = json.loads(os.environ["NEEDS"])
    required, skips, check_codeql = expected_jobs(event, needs)
    verified_plan = verify_event_plan(needs)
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
                verify_codeql(api_rows(checks_url, "check_runs"), pr["number"],
                              head=verified_plan["head"], repository=os.environ["GITHUB_REPOSITORY"],
                              retirements=verified_plan["codeql_retirements"])
            break
        except Pending as exc:
            if time.monotonic() >= deadline:
                raise ValueError(str(exc)) from exc
            print(str(exc), flush=True)
            time.sleep(5)
    if verified_plan["codeql_retirements"]:
        print("Retired configuration korda/java-kotlin: Java analysis not run because the exact reviewed "
              "FOUNDATION metadata has no analyzable Java. Active CodeQL analyses succeeded.")
    print("Verified " + ", ".join(sorted(required)) + (" and the PR CodeQL disposition." if check_codeql else "."))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(f"CI verification failed: {error}")
