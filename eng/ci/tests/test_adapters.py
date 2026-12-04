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
        sparse = workflow.split("sparse-checkout:", 1)[1].split("      - name:", 1)[0]
        self.assertIn("eng/ci", sparse)
        self.assertIn("scripts/ci", sparse)
