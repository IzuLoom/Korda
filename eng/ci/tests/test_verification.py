"""Keep the final gate aligned with planned lanes and reject missing or stale jobs."""

import contextlib
import copy
import io
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from registry import CHECKS, MACHINES, REHEARSAL_NAME, RETIRED_JAVA_CONFIGURATION, jobs_for, lanes_for, product_jobs
from verification import GATE, Pending, expected_jobs, latest_jobs, verify_codeql, verify_jobs

SCOPE = {"head": "a" * 40, "repository": "IzuLoom/Korda"}
OBSERVED = json.loads((Path(__file__).parent / "fixtures/codeql_retirement.json").read_text())


def job(name, conclusion="success", *, attempt=1, status="completed"):
    return {"name": name, "run_attempt": attempt, "conclusion": conclusion, "status": status}


def needs(checks=(), *, event="pull_request", languages=None, release_rehearsal=False):
    languages = list(languages if languages is not None else (["actions", "python"] if checks else []))
    lanes = lanes_for(checks)
    plan = {"schema_version": 1, "event": event, "affected_checks": list(checks), "deferred": {},
            "lanes": lanes, "product_jobs": product_jobs(lanes), "codeql_languages": languages, "codeql_retirements": [],
            "release_rehearsal": release_rehearsal,
            "machine_requirements": {lane["machine"]: MACHINES[lane["machine"]] for lane in lanes},
            "job_plan": jobs_for(event, lanes, languages, release_rehearsal=release_rehearsal)}
    groups = {name: {"result": result} for name, result in plan["job_plan"]["groups"].items()}
    groups["plan"]["outputs"] = {"plan": json.dumps(plan)}
    return groups


def check(number, conclusion, check_id=1, slug="github-advanced-security"):
    return {"id": check_id, "name": "CodeQL", "head_sha": SCOPE["head"],
            "app": {"id": 57789, "slug": slug, "owner": {"login": "github"}}, "status": "completed",
            "conclusion": conclusion, "details_url": "test", "pull_requests": [],
            "output": {"summary": f"[View alerts](/security/code-scanning?query=pr%3A{number}+tool%3ACodeQL)"}}


class VerificationTests(unittest.TestCase):
    def test_readme_only_pr(self):
        required, skips, codeql = expected_jobs("pull_request", needs())
        self.assertEqual(required, {"Plan module checks", "security / Secret scan", "security / Dependency review"})
        self.assertIn(REHEARSAL_NAME, skips)
        self.assertFalse(codeql)
        jobs = [job(name) for name in required] + [job(name, "skipped") for name in skips]
        verify_jobs(jobs + [job(GATE, None, status="in_progress")], required, skips, GATE)

    def test_rehearsal_requires_each_reusable_job_for_the_merge_queue(self):
        groups = needs(["mxc-ci"], event="merge_group", release_rehearsal=True)
        required, skips, _ = expected_jobs("merge_group", groups)
        stages = {REHEARSAL_NAME + " / " + name for name in (
            "Stamp release version", "Assemble Maven package", "Verify release",
            "Native (linux-x86_64)", "Native (macos-aarch64)", "Native (windows-x86_64)",
            "Consume (linux-x86_64)", "Consume (macos-aarch64)", "Consume (windows-x86_64)",
        )}
        self.assertEqual(stages, {name for name in required if name.startswith(REHEARSAL_NAME)})
        self.assertNotIn(REHEARSAL_NAME, skips)
        verify_jobs([job(name) for name in required], required, skips, GATE)
        for name in stages:
            with self.subTest(name=name):
                others = [job(value) for value in required - {name}]
                with self.assertRaises(Pending):
                    verify_jobs(others, required, skips, GATE)
                with self.assertRaises(ValueError):
                    verify_jobs(others + [job(name, "skipped")], required, skips, GATE)
        groups["rehearsal"]["result"] = "skipped"
        with self.assertRaisesRegex(ValueError, "rehearsal: expected success"):
            expected_jobs("merge_group", groups)

    def test_each_planned_matrix_member_must_finish(self):
        required, skips, codeql = expected_jobs("pull_request", needs(["mxc-foundation", "mxc-ci"]))
        self.assertTrue(codeql)
        self.assertIn("Check mxc-ci-linux", required)
        self.assertNotIn("Build mxc / build", required)
        self.assertNotIn("Rehearse mxc release / build", required)
        jobs = [job(name) for name in required]
        verify_jobs(jobs, required, skips, GATE)
        for name in ("Check mxc-ci-linux", "security / CodeQL (actions)"):
            others = [row for row in jobs if row["name"] != name]
            with self.assertRaises(Pending):
                verify_jobs(others, required, skips, GATE)
            for result in ("skipped", "failure", "cancelled", "timed_out", "neutral", "action_required", None):
                with self.subTest(name=name, result=result), self.assertRaises(ValueError):
                    verify_jobs(others + [job(name, result)], required, skips, GATE)
            with self.assertRaises(Pending):
                verify_jobs(others + [job(name, None, status="in_progress")], required, skips, GATE)

    def test_plan_and_group_fail_closed(self):
        for name in ("plan", "checks", "security"):
            groups = needs(["mxc-foundation"])
            groups[name]["result"] = "skipped"
            with self.subTest(group=name), self.assertRaises(ValueError):
                expected_jobs("pull_request", groups)
        for malformed in ({}, {"schema_version": 0}, {"schema_version": 1, "event": "push"}):
            groups = needs()
            groups["plan"]["outputs"]["plan"] = json.dumps(malformed)
            with self.assertRaises((ValueError, KeyError)):
                expected_jobs("pull_request", groups)

    def test_only_declared_names_and_planned_skips_are_accepted(self):
        req, skips, _ = expected_jobs("pull_request", needs())
        for name, result in (("New test", "skipped"), ("Build mxc / build", "success"),
                             ("Rehearse mxc release / build", "success")):
            with self.assertRaises(ValueError):
                verify_jobs([job(n) for n in req] + [job(name, result)], req, skips, GATE)

    def test_tampered_or_duplicate_lane_plan_fails(self):
        for mutation in ("jobs", "duplicate", "unknown_group", "disposition"):
            groups = needs(["mxc-foundation"])
            plan = json.loads(groups["plan"]["outputs"]["plan"])
            if mutation == "jobs": plan["job_plan"]["required"].append("Build mxc / build")
            if mutation == "duplicate": plan["lanes"].append(plan["lanes"][0])
            if mutation == "unknown_group": groups["build"] = {"result": "success"}
            if mutation == "disposition": plan["affected_checks"].append("mxc-aot")
            groups["plan"]["outputs"]["plan"] = json.dumps(plan)
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                expected_jobs("pull_request", groups)

    def test_the_product_job_and_all_of_its_check_requirements_are_mandatory(self):
        groups = needs(["mxc-aot"])
        required, skips, _ = expected_jobs("pull_request", groups)
        name = "Check mxc-candidate-linux"
        self.assertIn(name, required)
        with self.assertRaises(Pending):
            verify_jobs([job(value) for value in required if value != name], required, skips, GATE)
        for mutation in ("omit_machine", "runner", "backend", "cohort", "floor", "product"):
            changed = copy.deepcopy(groups)
            plan = json.loads(changed["plan"]["outputs"]["plan"])
            if mutation == "omit_machine": plan["lanes"].pop()
            if mutation == "runner": plan["lanes"][0]["runner"] = "unplanned-runner"
            if mutation == "backend": plan["lanes"][0]["backends"] = []
            if mutation == "cohort": plan["lanes"][0]["same_main_jar"] = False
            if mutation == "product": plan["product_jobs"] = []
            if mutation == "floor": plan["machine_requirements"]["linux"]["libc_version"] = "2.41"
            changed["plan"]["outputs"]["plan"] = json.dumps(plan)
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                expected_jobs("pull_request", changed)

    def test_merge_queue_and_non_pr_runs(self):
        for event in ("merge_group", "push", "schedule", "workflow_dispatch"):
            req, skips, codeql = expected_jobs(event, needs(["mxc-foundation"], event=event))
            self.assertIn("security / Dependency review", skips)
            self.assertNotIn("Rehearse mxc release / build", req)
            self.assertFalse(codeql)

    def test_rerun_uses_latest_result_of_each_job(self):
        jobs = [job("a"), job("b", "failure"), job("b", attempt=2), job("b", "cancelled", attempt=3)]
        verify_jobs(latest_jobs(jobs, 2), {"a", "b"}, set(), GATE)
        with self.assertRaises(ValueError):
            verify_jobs(latest_jobs(jobs, 3), {"a", "b"}, set(), GATE)
        with self.assertRaises(ValueError):
            verify_jobs(latest_jobs(jobs + [job("b", attempt=2)], 2), {"a", "b"}, set(), GATE)

    def test_codeql_verdict_is_scoped_to_provider_and_pr(self):
        unrelated = [check(11, "success"), check(1, "success", slug="github-actions")]
        with self.assertRaises(Pending): verify_codeql(unrelated, 1, **SCOPE)
        passed = check(1, "success")
        verify_codeql(unrelated + [passed], 1, **SCOPE)
        with self.assertRaises(ValueError): verify_codeql(unrelated + [passed, check(1, "failure", 2)], 1, **SCOPE)
        pending = check(1, None, 3)
        pending["status"] = "in_progress"
        with self.assertRaises(Pending): verify_codeql([passed, pending], 1, **SCOPE)
        pending["output"]["summary"] = None
        with self.assertRaises(Pending): verify_codeql([passed, pending], 1, **SCOPE)

    def test_observed_neutral_requires_explicit_retirement_and_reports_no_java_scan(self):
        neutral = OBSERVED["neutral"]
        scope = {**SCOPE, "head": neutral["head_sha"]}
        with self.assertRaises(ValueError):
            verify_codeql([neutral], 8, **scope)
        with contextlib.redirect_stdout(io.StringIO()) as output:
            verify_codeql([neutral], 8, retirements=[RETIRED_JAVA_CONFIGURATION], **scope)
        self.assertIn("Java analysis was not run", output.getvalue())
        for retired in (["korda/python"], [RETIRED_JAVA_CONFIGURATION, "korda/actions"]):
            with self.subTest(retired=retired), self.assertRaises(ValueError):
                verify_codeql([neutral], 8, retirements=retired, **scope)

    def test_observed_high_alert_cannot_be_disguised_as_retirement(self):
        # These are the provider's actual paired outputs, linked by details_url.
        # Both have the same title; only one is a missing-config-only disposition.
        for conclusion, annotations in (("failure", 1), ("neutral", 1), ("failure", 0), ("neutral", 0)):
            alert = copy.deepcopy(OBSERVED["prior_alert"])
            alert["conclusion"] = conclusion
            alert["output"]["annotations_count"] = annotations
            with self.subTest(conclusion=conclusion, annotations=annotations), self.assertRaises(ValueError):
                verify_codeql([alert], 8, head=alert["head_sha"], repository=SCOPE["repository"],
                              retirements=[RETIRED_JAVA_CONFIGURATION])

    def test_retirement_requires_the_complete_unaltered_provider_shape(self):
        neutral = OBSERVED["neutral"]
        summary = neutral["output"]["summary"]
        mutations = [
            ("summary", summary.replace("korda/java-kotlin", "korda/python")),
            ("summary", summary.replace("ci.yml", "other.yml")),
            ("summary", summary.replace("refs/heads/mxc", "refs/heads/main")),
            ("summary", summary.replace("/IzuLoom/Korda/", "/other/repo/")),
            ("summary", summary + "\n### New alerts\n1 high"),
            ("summary", summary + "\n"),
            ("title", "2 configurations not found"),
            ("text", "Additional alerts"),
            ("text", ""),
            ("annotations_count", 1),
            ("annotations_count", False),
        ]
        for field, value in mutations:
            row = copy.deepcopy(neutral)
            row["output"][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                verify_codeql([row], 8, head=row["head_sha"], repository=SCOPE["repository"],
                              retirements=[RETIRED_JAVA_CONFIGURATION])
        for field in ("text", "annotations_count"):
            row = copy.deepcopy(neutral)
            del row["output"][field]
            with self.subTest(missing=field), self.assertRaises(ValueError):
                verify_codeql([row], 8, head=row["head_sha"], repository=SCOPE["repository"],
                              retirements=[RETIRED_JAVA_CONFIGURATION])

    def test_retirement_is_scoped_to_exact_provider_head_and_unambiguous_pr(self):
        for mutation in ("provider_id", "provider_slug", "provider_owner", "head", "other_pr", "ambiguous_pr"):
            row = copy.deepcopy(OBSERVED["neutral"])
            scope = {**SCOPE, "head": row["head_sha"], "retirements": [RETIRED_JAVA_CONFIGURATION]}
            if mutation == "provider_id": row["app"]["id"] = 1
            if mutation == "provider_slug": row["app"]["slug"] = "github-actions"
            if mutation == "provider_owner": row["app"]["owner"]["login"] = "other"
            if mutation == "head": row["head_sha"] = "b" * 40
            if mutation == "other_pr":
                row["pull_requests"] = [{"number": 9}]
                row["output"]["summary"] = row["output"]["summary"].replace("pr%3A8+", "pr%3A9+")
            if mutation == "ambiguous_pr": row["pull_requests"].append({"number": 9})
            with self.subTest(mutation=mutation), self.assertRaises((Pending, ValueError)):
                verify_codeql([row], 8, **scope)

    def test_newer_pending_or_failed_verdict_cannot_be_masked_by_retirement(self):
        neutral = OBSERVED["neutral"]
        scope = {**SCOPE, "head": neutral["head_sha"], "retirements": [RETIRED_JAVA_CONFIGURATION]}
        for mutation in ("failure", "pending", "unattributed"):
            newer = copy.deepcopy(neutral)
            newer["id"] += 1
            if mutation == "failure": newer["conclusion"] = "failure"
            if mutation == "pending": newer["status"] = "in_progress"
            if mutation == "unattributed":
                newer["output"]["summary"] = None
                newer["pull_requests"] = []
            with self.subTest(mutation=mutation), self.assertRaises((Pending, ValueError)):
                verify_codeql([neutral, newer], 8, **scope)
        other = copy.deepcopy(neutral)
        other["id"] += 1
        other["pull_requests"] = [{"number": 9}]
        other["output"]["summary"] = other["output"]["summary"].replace("pr%3A8+", "pr%3A9+")
        with contextlib.redirect_stdout(io.StringIO()):
            verify_codeql([neutral, other], 8, **scope)

    def test_retirement_does_not_relax_active_job_success(self):
        groups = needs(["mxc-foundation", "mxc-ci"])
        declared = json.loads(groups["plan"]["outputs"]["plan"])
        declared["codeql_retirements"] = [RETIRED_JAVA_CONFIGURATION]
        groups["plan"]["outputs"]["plan"] = json.dumps(declared)
        required, skips, _ = expected_jobs("pull_request", groups)
        for language in ("actions", "python"):
            name = f"security / CodeQL ({language})"
            self.assertIn(name, required)
            for result in ("neutral", "failure", "skipped", "cancelled"):
                rows = [job(value, result if value == name else "success") for value in required]
                with self.subTest(language=language, result=result), self.assertRaises(ValueError):
                    verify_jobs(rows, required, skips, GATE)
