import json
import unittest

from verification import GATE, Pending, expected_jobs, latest_jobs, verify_codeql, verify_jobs


def job(name, conclusion="success", *, attempt=1, status="completed"):
    return {"name": name, "run_attempt": attempt, "conclusion": conclusion, "status": status}


def needs(modules=(), products=(), *, event="pull_request"):
    plan = {"modules": list(modules), "products": list(products), "versions": dict.fromkeys(modules, "0-SNAPSHOT")}
    return {
        "plan": {"result": "success", "outputs": {"plan": json.dumps(plan)}},
        "build": {"result": "success" if modules else "skipped"},
        "rehearse": {"result": "success" if products and event in ("pull_request", "merge_group") else "skipped"},
        "security": {"result": "success"},
    }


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
        groups = needs(["first", "second"], ["product"])
        required, skips, codeql = expected_jobs("pull_request", groups)
        self.assertTrue(codeql)
        self.assertIn("Rehearse product release / build", required)
        self.assertIn("Build second / build", required)
        jobs = [job(name) for name in required]
        verify_jobs(jobs, required, skips, GATE)
        for name in ("Build second / build", "security / CodeQL (actions)", "Rehearse product release / build"):
            others = [row for row in jobs if row["name"] != name]
            with self.assertRaises(Pending):
                verify_jobs(others, required, skips, GATE)
            for result in ("skipped", "failure", "cancelled", "timed_out", "neutral", "action_required", None):
                with self.subTest(name=name, result=result), self.assertRaises(ValueError):
                    verify_jobs(others + [job(name, result)], required, skips, GATE)
            with self.assertRaises(Pending):
                verify_jobs(others + [job(name, None, status="in_progress")], required, skips, GATE)

    def test_plan_and_group_fail_closed(self):
        for name in ("plan", "build", "rehearse", "security"):
            groups = needs(["mod"], ["product"])
            groups[name]["result"] = "skipped"
            with self.subTest(group=name), self.assertRaises(ValueError):
                expected_jobs("pull_request", groups)
        for plan in ({}, {"modules": "x", "products": []}, {"modules": [], "products": [], "versions": []}):
            groups = needs()
            groups["plan"]["outputs"]["plan"] = json.dumps(plan)
            with self.assertRaises((ValueError, KeyError)):
                expected_jobs("pull_request", groups)

    def test_only_planned_skips_are_accepted(self):
        req, skips, _ = expected_jobs("pull_request", needs())
        with self.assertRaises(ValueError):
            verify_jobs([job(name) for name in req] + [job("New test", "skipped")], req, skips, GATE)

    def test_merge_queue_and_non_pr_runs(self):
        for event in ("merge_group", "push", "schedule", "workflow_dispatch"):
            req, skips, codeql = expected_jobs(event, needs(["mod"], ["product"], event=event))
            self.assertIn("security / Dependency review", skips)
            self.assertEqual("Rehearse product release / build" in req, event == "merge_group")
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
        with self.assertRaises(Pending):
            verify_codeql(unrelated, 1)
        passed = check(1, "success")
        verify_codeql(unrelated + [passed], 1)
        with self.assertRaises(ValueError):
            verify_codeql(unrelated + [passed, check(1, "failure", 2)], 1)
        pending = check(1, None, 3)
        pending["status"] = "in_progress"
        with self.assertRaises(Pending):
            verify_codeql([passed, pending], 1)
        pending["output"]["summary"] = None
        with self.assertRaises(Pending):
            verify_codeql([passed, pending], 1)
