"""Protect compatibility entrypoints and the workflow boundaries during migration."""

import json
from pathlib import Path
import subprocess
import sys
import unittest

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
        for name in ("products", "plan", "verification", "check_release_pom", "product_release",
                     "release_tag", "release_notes", "sync_product_choices"):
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

    def test_legacy_discovery_preserves_wrapper_identity_and_runs_canonical_tests(self):
        for pattern in ("test_plan.py", "test_release_pom.py"):
            result = subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "scripts/ci",
                                     "-p", pattern, "-v"], cwd=ROOT, capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertRegex(result.stderr, r"Ran [1-9][0-9]* tests")
            self.assertNotIn("tests ran", result.stderr)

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

    def test_declared_native_image_lanes_use_the_reviewed_community_toolchain(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        setup = workflow.split("- uses: graalvm/setup-graalvm@", 1)[1].split("      - name:", 1)[0]
        self.assertIn("if: matrix.graalvm", setup)
        self.assertIn("distribution: graalvm-community", setup)
        self.assertIn("version: '25.6.5.1'", setup)
        self.assertIn("java-version: '25'", setup)
