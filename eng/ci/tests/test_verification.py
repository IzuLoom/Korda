"""Keep the final gate aligned with planned lanes and reject missing or stale jobs."""

import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from registry import CHECKS, jobs_for
from verification import GATE, Pending, expected_jobs, latest_jobs, verify_codeql, verify_jobs


def job(name, conclusion="success", *, attempt=1, status="completed"):
    return {"name": name, "run_attempt": attempt, "conclusion": conclusion, "status": status}


def needs(checks=(), *, event="pull_request", languages=None):
    languages = list(languages if languages is not None else (["actions", "python"] if checks else []))
    lanes = [{"check": name, **{key: CHECKS[name][key] for key in ("runner", "java", "graalvm")}} for name in checks]
    plan = {"schema_version": 1, "event": event, "affected_checks": list(checks), "deferred": {},
            "lanes": lanes, "codeql_languages": languages, "job_plan": jobs_for(event, lanes, languages)}
    groups = {name: {"result": result} for name, result in plan["job_plan"]["groups"].items()}
    groups["plan"]["outputs"] = {"plan": json.dumps(plan)}
    return groups


def check(number, conclusion, check_id=1, slug="github-advanced-security"):
    return {"id": check_id, "name": "CodeQL", "app": {"slug": slug}, "status": "completed",
            "conclusion": conclusion, "details_url": "test", "pull_requests": [],
            "output": {"summary": f"[View alerts](/security/code-scanning?query=pr%3A{number}+tool%3ACodeQL)"}}


class VerificationTests(unittest.TestCase):
    def test_readme_only_pr(self):
        required, skips, codeql = expected_jobs("pull_request", needs())
        self.assertEqual(required, {"Plan module checks", "security / Secret scan", "security / Dependency review"})
        self.assertFalse(codeql)
        jobs = [job(name) for name in required] + [job(name, "skipped") for name in skips]
        verify_jobs(jobs + [job(GATE, None, status="in_progress")], required, skips, GATE)

    def test_each_planned_matrix_member_must_finish(self):
        required, skips, codeql = expected_jobs("pull_request", needs(["mxc-foundation", "mxc-ci"]))
        self.assertTrue(codeql)
        self.assertIn("Check mxc-foundation", required)
        self.assertNotIn("Build mxc / build", required)
        self.assertNotIn("Rehearse mxc release / build", required)
        jobs = [job(name) for name in required]
        verify_jobs(jobs, required, skips, GATE)
        for name in ("Check mxc-foundation", "security / CodeQL (actions)", "Check mxc-ci"):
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
        with self.assertRaises(Pending): verify_codeql(unrelated, 1)
        passed = check(1, "success")
        verify_codeql(unrelated + [passed], 1)
        with self.assertRaises(ValueError): verify_codeql(unrelated + [passed, check(1, "failure", 2)], 1)
        pending = check(1, None, 3)
        pending["status"] = "in_progress"
        with self.assertRaises(Pending): verify_codeql([passed, pending], 1)
        pending["output"]["summary"] = None
        with self.assertRaises(Pending): verify_codeql([passed, pending], 1)
