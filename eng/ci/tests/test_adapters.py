"""Protect compatibility entrypoints and the workflow boundaries during migration."""

import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]


class AdapterTests(unittest.TestCase):
    def test_product_and_plan_cli_parity(self):
        for name, arguments in (("products", ["mxc", "--tree", "HEAD"]), ("plan", ["--full"])):
            results = []
            for directory in ("eng/ci", "scripts/ci"):
                result = subprocess.check_output([sys.executable, str(ROOT / directory / (name + ".py")), *arguments], cwd=ROOT, text=True)
                results.append(json.loads(result))
            self.assertEqual(results[0], results[1])

    def test_legacy_paths_are_thin_adapters_to_one_implementation(self):
        for name in ("products", "plan", "verification"):
            text = (ROOT / "scripts/ci" / (name + ".py")).read_text()
            self.assertIn("load(__name__, __file__)", text)
            self.assertNotIn("def ", text)
            self.assertLess(len(text.splitlines()), 10)

    def test_workflow_no_longer_executes_library_or_uploads_ordinary_builds(self):
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        build = (ROOT / ".github/workflows/build.yml").read_text()
        self.assertNotIn("smoke", ci + build)
        self.assertNotIn("-jar", ci + build)
        self.assertNotIn("rehearse:", ci)
        self.assertNotIn("upload-artifact", ci)
        self.assertNotIn("Retain the verified development package", build)
        self.assertIn("inputs.release_tag_oid != ''", build)
        self.assertIn("python3 eng/ci/run.py --github-event --list", ci)
        self.assertIn("CI / Verification", ci)
        self.assertIn("Branch verification", ci)

    def test_sparse_verification_checkout_contains_canonical_controls(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        verification = workflow.split("  verification:\n", 1)[1]
        self.assertIn("fetch-depth: 0", verification)
        self.assertIn("ref: ${{ github.event.pull_request.head.sha || github.sha }}", verification)
        sparse = workflow.split("sparse-checkout:", 1)[1].split("      - name:", 1)[0]
        self.assertIn("eng/ci", sparse)
        self.assertIn("scripts/ci", sparse)

    def test_legacy_discovery_does_not_mutate_the_outer_loader(self):
        from test_release_compat import load_tests
        outer = unittest.TestLoader()
        outer._top_level_dir = "outer-project"
        # Older Ubuntu Python 3.12 keeps discover()'s new top-level directory;
        # nested discovery must therefore never use this outer loader.
        with patch.object(outer, "discover", side_effect=AssertionError("Outer loader reused")):
            suite = load_tests(outer, unittest.TestSuite(), "test_*.py")
        self.assertGreater(suite.countTestCases(), 0)
        self.assertEqual("outer-project", outer._top_level_dir)

    def test_codeql_always_pairs_the_checked_commit_and_analysis_ref(self):
        workflow = (ROOT / ".github/workflows/security.yml").read_text()
        analysis = workflow.split("- uses: github/codeql-action/analyze@", 1)[1]
        self.assertIn("ref: ${{ inputs.tag_ref ||", analysis)
        self.assertIn("format('refs/pull/{0}/head', github.event.pull_request.number)", analysis)
        self.assertIn("|| github.ref)", analysis)
        self.assertIn("sha: ${{ inputs.commit || github.sha }}", analysis)

    def test_cache_writing_checks_checkout_only_the_triggering_event_commit(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        checks = workflow.split("  checks:\n", 1)[1].split("  security:\n", 1)[0]
        self.assertIn("ref: ${{ github.event.pull_request.head.sha || github.sha }}", checks)
        self.assertNotIn("ref: ${{ fromJSON(needs.plan.outputs.plan).head }}", checks)
        self.assertIn("persist-credentials: false", checks)
