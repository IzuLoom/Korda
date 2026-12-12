#!/usr/bin/env python3
"""Validate maintained independent review evidence without manufacturing approval."""

from __future__ import annotations

import argparse
import ast
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/compatibility"))
from baseline import DESIGN, compare_sources, read_json

# The source-disposition baseline and the later local Linux qualification
# profile have separately reviewed authorities.
INTEGRATION_DESIGN = "59761bcdc01911fa4dd3f87403252e9981da53e5"
INTEGRATION_PLAN = "e192383148a7b4090c4dc60727dc378ff7823975"
HISTORICAL_REVIEW = "dee309426999d014762a22c3969e3ea0dc0bbd71"
HISTORICAL_REGISTRY = "eng/ci/registry.py"
HISTORICAL_COMMAND = "python3 eng/ci/run.py --check "


def contains_commit(tip, value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{40}", value):
        return False
    base = subprocess.run(["git", "merge-base", value, tip], cwd=ROOT,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    return base.returncode == 0 and base.stdout.strip() == value


def require_reviewed_tree(commit):
    """Allow review bookkeeping only after approval of an exact product tree."""
    bookkeeping = {"docs/reviews/mxc-implementation.json", "docs/reviews/mxc-implementation.md"}
    changed = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", commit, "--"], cwd=ROOT)
    staged = subprocess.check_output(["git", "diff", "--cached", "--no-renames", "--name-only", "-z", commit, "--"], cwd=ROOT)
    committed = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", commit, "HEAD", "--"], cwd=ROOT)
    untracked = subprocess.check_output(["git", "ls-files", "--others", "--exclude-standard", "-z"], cwd=ROOT)
    paths = (committed + changed + staged + untracked).split(b"\0")
    unexpected = {path.decode("utf-8") for path in paths if path} - bookkeeping
    if unexpected:
        raise ValueError("The current product differs from the independently reviewed source: " + ", ".join(sorted(unexpected)))


def review_inputs(checks):
    """Require the review's actual ancestors, never itself or a downstream gate."""
    required = set()
    visited = set()

    def visit(name, active):
        if name in active:
            raise ValueError("Cyclic review acceptance dependencies: " + name)
        if name in visited:
            return
        for dependency in checks[name]["dependencies"]:
            visit(dependency, active | {name})
            required.add(dependency)
        visited.add(name)

    visit("mxc-review", set())
    return required


def historical_checks(reviewed, decision="approved"):
    """Interpret the gate table at the commit used by a historical review."""
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT)

    revision = reviewed or HISTORICAL_REVIEW
    if decision == "pending" and not git("ls-tree", revision, "--", HISTORICAL_REGISTRY):
        revision = HISTORICAL_REVIEW
    if not git("ls-tree", revision, "--", HISTORICAL_REGISTRY):
        raise ValueError("The reviewed source does not contain its historical task table")
    table = ast.parse(git("show", revision + ":" + HISTORICAL_REGISTRY))
    assignments = [node.value for node in table.body if isinstance(node, ast.Assign)
                   and any(isinstance(name, ast.Name) and name.id == "CHECKS" for name in node.targets)]
    if len(assignments) != 1:
        raise ValueError("Expected one literal historical task table")
    checks = ast.literal_eval(assignments[0])
    if not isinstance(checks, dict):
        raise ValueError("Expected a historical task table")
    paths = set(git("ls-tree", "-rz", "--name-only", revision, "--").split(b"\0"))
    return checks, paths


def finding_blocks(finding, profile, candidate, reviews, gates):
    scope = finding.get("requiredFor", "integration")
    if scope == "integration":
        return True
    if scope != "promotion" or finding["disposition"] != "open":
        raise ValueError("Unknown open-finding scope: " + finding["id"])
    assessment = finding.get("integrationAssessment", {})
    if (assessment.get("reviewer") != finding["reviewer"]
            or assessment.get("severity") not in {"low", "moderate", "high"}
            or not all(assessment.get(key) for key in ("contractBasis", "observation", "reopenCondition"))
            or not finding.get("retestCondition")
            or not re.fullmatch(r"[0-9a-f]{64}", assessment.get("candidateSha256", ""))):
        raise ValueError("A promotion-only finding requires a noncritical independent scope assessment: " + finding["id"])
    required = assessment.get("requiredChecks", [])
    if not required or len(set(required)) != len(required) or not set(required) <= gates.keys():
        raise ValueError("Missing required gate evidence for " + finding["id"])
    # R08's scoped disposition relies on both the full-duplex and constrained-heap
    # controls on these candidate bytes. A record cannot silently drop either.
    if finding["id"] == "MXC-R08" and not {"mxc-streams", "mxc-performance"}.issubset(required):
        raise ValueError("MXC-R08 requires candidate evidence from mxc-streams and mxc-performance")
    reports = [review for review in reviews if review.get("finding") == finding["id"]
               and review.get("reviewer") == finding["reviewer"] and review.get("owner") == finding["owner"]
               and review.get("candidateSha256") == assessment["candidateSha256"]
               and re.fullmatch(r"[0-9a-f]{64}", review.get("observationSha256", ""))]
    if not reports:
        raise ValueError("Missing independent candidate observation for " + finding["id"])
    if profile == "release" or not candidate:
        return True
    if candidate != assessment["candidateSha256"]:
        if finding["id"] != "MXC-R08":
            return True
        audits = [row for row in reviews if row.get("finding") == finding["id"]
                  and row.get("reviewer") == finding["reviewer"] and row.get("owner") == finding["owner"]
                  and row.get("candidateSha256") == candidate and "versionStampReview" in row]
        if len(audits) != 1:
            return True
        audit = audits[0]["versionStampReview"]
        original = ("observationSha256", "observedBuildLogSha256", "observedImageSha256",
                    "behaviorInputsSha256", "buildCommandSha256")
        if (audit.get("result") != "version-stamp-only" or audit.get("assessedCandidateSha256") != candidate
                or audit.get("observedCandidateSha256") != assessment["candidateSha256"]
                or not all(re.fullmatch(r"[0-9a-f]{64}", audit.get(key, "")) for key in (*original, "entryComparisonSha256"))
                or not any(all(row.get(key) == audit[key] for key in original) for row in reports)):
            return True
        summary = json.dumps(audit, sort_keys=True, separators=(",", ":")).encode()
        if hashlib.sha256(summary).hexdigest() != audits[0].get("auditSha256"):
            return True
    return any(gates[name]["status"] != "accepted" or not gates[name].get("lanes")
               or any(lane.get("candidateSha256") != candidate for lane in gates[name]["lanes"])
               for name in required)


def validate(path, *, check_current_tree=True):
    record = read_json(Path(path).read_bytes())
    if record.get("schemaVersion") != 1 or record.get("designCommit") != DESIGN:
        raise ValueError("Review record does not identify the fixed contract cohort")
    if record.get("integrationDesignCommit") != INTEGRATION_DESIGN or record.get("planCommit") != INTEGRATION_PLAN:
        raise ValueError("Review record uses a different integration Design or Plan")
    profile = record.get("validationProfile", "release")
    if profile not in {"local-linux-integration", "release"}:
        raise ValueError("Unknown review validation profile")
    baseline = compare_sources()
    if record.get("sourceRows") != len(baseline["sourceDispositions"]) or record.get("publicDeclarations") != len(baseline["symbols"]):
        raise ValueError("Review traceability omits original source or public declaration rows")
    gates = record.get("gates", [])
    by_check = {row["check"]: row for row in gates}
    reviewed = record.get("reviewedCommit")
    if reviewed is not None and not contains_commit("HEAD", reviewed):
        raise ValueError("The checkout does not contain the recorded review commit")
    reviewed_checks, historical_paths = historical_checks(reviewed, record.get("decision"))
    if set(by_check) != set(reviewed_checks) or len(by_check) != len(gates):
        raise ValueError("Independent review must dispose every registered task exactly once")
    for row in baseline["sourceDispositions"]:
        if any(task.lower() not in by_check for task in row["tasks"]):
            raise ValueError("Source disposition has no task-owned acceptance route: " + row["sourceId"])
    pending = []
    prerequisites = review_inputs(reviewed_checks)
    for check, spec in reviewed_checks.items():
        row = by_check[check]
        if row.get("command") != HISTORICAL_COMMAND + check or not row.get("outcome"):
            raise ValueError("Review lacks a reproducible command or concrete outcome for " + check)
        driver = spec["driver"]
        if driver and (check in prerequisites or row.get("status") == "accepted") and driver.encode() not in historical_paths:
            raise ValueError("The reviewed task driver is missing: " + driver)
        if row.get("status") not in {"accepted", "blocked", "unverified"}:
            raise ValueError("Unsupported review gate disposition: " + check)
        integration = row.get("mergeCommit")
        if integration is not None and not contains_commit(reviewed or "HEAD", integration):
            raise ValueError("The reviewed source does not contain the recorded integration commit for " + check)
        if row["status"] != "accepted":
            if not row.get("retestCondition"):
                raise ValueError("A pending gate requires its concrete retest condition: " + check)
            if check in prerequisites:
                pending.append(check + ": " + row["retestCondition"])
            continue
        if not row.get("integrationPr") or integration is None:
            raise ValueError("Accepted task has no integrated implementation identity: " + check)
        if row.get("ci") != "passed":
            raise ValueError("Accepted task has not passed its declared CI jobs: " + check)
        lanes = row.get("lanes", [])
        machines = {lane.get("machine") for lane in lanes}
        required = set(spec["machines"])
        if not machines or not machines <= required or len(machines) != len(lanes):
            raise ValueError("Accepted task lacks a valid, distinct execution host: " + check)
        if profile == "release" and machines != required:
            raise ValueError("Full release review omits a required execution host: " + check)
        for lane in lanes:
            observed = lane.get("backends", [])
            deferred = lane.get("deferredBackends", [])
            if not isinstance(observed, list) or not isinstance(deferred, list):
                raise ValueError("Malformed backend observations for " + check)
            deferred_names = [item["backend"] for item in deferred]
            accounted = observed + deferred_names
            if (lane.get("result") != "passed" or sorted(accounted) != sorted(spec["backends"])
                    or (spec["backends"] and not observed)):
                raise ValueError("Missing positive evidence or duplicate backend disposition for " + check)
            if deferred and (profile != "local-linux-integration" or
                             any(not all(item.get(field) for field in ("probe", "reason", "retestCondition"))
                                 for item in deferred)):
                raise ValueError("Deferred backend lacks a local prerequisite probe and replay condition: " + check)
            if spec["same_main_jar"] or check in {"mxc-packaging", "mxc-compatibility"}:
                digest = lane.get("candidateSha256")
                if not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest) or digest != record.get("candidateSha256"):
                    raise ValueError("Reviewed lane did not identify the same candidate bytes: " + check)
    reviews = record.get("independentReviews", [])
    findings = record.get("findings", [])
    if not findings:
        raise ValueError("Review needs concrete findings and dispositions, not only gate headings")
    identifiers = set()
    for finding in findings:
        if finding.get("id") in identifiers or not all(finding.get(key) for key in ("id", "reviewer", "owner", "problem", "disposition")):
            raise ValueError("Malformed independent review finding")
        identifiers.add(finding["id"])
        if finding["reviewer"] == finding["owner"]:
            raise ValueError("An implementation author cannot supply its independent approval")
        if finding["disposition"] == "fixed":
            if not finding.get("fix") or not finding.get("revalidation"):
                raise ValueError("A fixed finding needs its concrete correction and revalidation")
        elif finding["disposition"] in {"open", "blocked"}:
            if finding_blocks(finding, profile, record.get("candidateSha256"), reviews, by_check):
                pending.append(finding["id"] + ": " + finding["problem"])
        else:
            raise ValueError("Unknown finding disposition")
    if not reviews or any(not all(row.get(key) for key in ("reviewer", "owner", "scope", "source", "conclusion"))
                          or row["reviewer"] == row["owner"] for row in reviews):
        raise ValueError("Actual independent source reviews are required")
    for review in reviews:
        if "finding" in review and review["finding"] not in identifiers:
            raise ValueError("Independent review refers to an unrecorded finding: " + str(review["finding"]))
    if record.get("decision") == "approved":
        if pending or reviewed is None or not re.fullmatch(r"[0-9a-f]{64}", record.get("candidateSha256", "")):
            raise ValueError("Review approval contradicts missing gates, source identity or candidate digest")
        if check_current_tree:
            require_reviewed_tree(reviewed)
    elif record.get("decision") == "pending":
        pending.append("The integrated product has not received final independent approval")
    else:
        raise ValueError("Unknown final review decision")
    return record, pending


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--record", type=Path, default=ROOT / "docs/reviews/mxc-implementation.json")
    parser.add_argument("--record-consistency", action="store_true",
                        help="validate truthful dispositions only; this does not execute or approve formal product review")
    arguments = parser.parse_args()
    try:
        record, pending = validate(arguments.record, check_current_tree=not arguments.record_consistency)
        if arguments.record_consistency:
            print("Review record is consistent; final decision=" + record["decision"]
                  + "; pending evidence=" + str(len(pending)) + ". No product acceptance is inferred.")
            return 0
        if pending:
            print("BLOCKED independent product review:\n- " + "\n- ".join(pending), file=sys.stderr)
            return 2
        print("Independent review, exact source dispositions and all integrated acceptance lanes agree")
        return 0
    except (OSError, SyntaxError, ValueError, AssertionError, KeyError, TypeError, subprocess.CalledProcessError) as error:
        print("FAILED review record: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
