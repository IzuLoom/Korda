"""Regress actual formal controls without requiring prior product acceptance."""

import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]


class AcceptanceControlTests(unittest.TestCase):
    def owner(self):
        review = ROOT / "eng/release/check-review.py"
        if not review.is_file():
            # A future owner is not a successful formal product check. Its first
            # source or record must supply the control that this test exercises.
            self.assertFalse((ROOT / "eng/release").exists())
            self.assertFalse((ROOT / "docs/reviews/mxc-implementation.json").exists())
            return None
        return review

    def invoke(self, owner, record, *, consistency=False):
        arguments = [sys.executable, str(owner), "--record", str(record)]
        if consistency:
            arguments.append("--record-consistency")
        return subprocess.run(arguments, cwd=ROOT, capture_output=True, text=True)

    def test_truthful_pending_record_does_not_become_formal_approval(self):
        owner = self.owner()
        if owner is None:
            return
        record = json.loads((ROOT / "docs/reviews/mxc-implementation.json").read_text())
        record["decision"] = "pending"
        with tempfile.TemporaryDirectory(prefix="mxc-review-control-") as temporary:
            path = Path(temporary) / "pending.json"
            path.write_text(json.dumps(record))
            consistency = self.invoke(owner, path, consistency=True)
            self.assertEqual(0, consistency.returncode, consistency.stdout + consistency.stderr)
            self.assertIn("No product acceptance is inferred", consistency.stdout)
            formal = self.invoke(owner, path)
            self.assertEqual(2, formal.returncode, formal.stdout + formal.stderr)
            self.assertIn("BLOCKED independent product review", formal.stderr)
            record["sourceRows"] -= 1
            path.write_text(json.dumps(record))
            invalid = self.invoke(owner, path, consistency=True)
            self.assertEqual(1, invalid.returncode, invalid.stdout + invalid.stderr)
            self.assertIn("FAILED review record", invalid.stderr)

    def test_review_uses_upstream_dependencies_without_a_self_or_release_cycle(self):
        owner = self.owner()
        if owner is None:
            return
        spec = importlib.util.spec_from_file_location("mxc_review_control", owner)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self.assertEqual(set(module.CHECKS) - {"mxc-review", "mxc-release-acceptance"}, module.review_inputs())
        original = list(module.CHECKS["mxc-review"]["dependencies"])
        try:
            module.CHECKS["mxc-review"]["dependencies"] += ["mxc-release-acceptance"]
            with self.assertRaisesRegex(ValueError, "Cyclic review"):
                module.review_inputs()
        finally:
            module.CHECKS["mxc-review"]["dependencies"] = original

    def test_review_identity_checks_index_worktree_and_rename_sources(self):
        owner = self.owner()
        if owner is None:
            return
        spec = importlib.util.spec_from_file_location("mxc_review_identity_control", owner)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        for mutation in ("clean", "bookkeeping", "ignored", "worktree", "index", "commit", "untracked", "restored-worktree", "rename"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory(prefix="mxc-review-git-") as temporary:
                directory = Path(temporary)
                module.ROOT = directory

                def git(*arguments):
                    return subprocess.check_output(["git", *arguments], cwd=directory,
                                                   stderr=subprocess.PIPE, text=True).strip()

                git("init", "--quiet", "--initial-branch=mxc")
                git("config", "user.name", "Review fixture")
                git("config", "user.email", "fixture@example.invalid")
                git("config", "commit.gpgsign", "false")
                product = directory / "product.java"
                product.write_text("reviewed source")
                record = directory / "docs/reviews/mxc-implementation.json"
                record.parent.mkdir(parents=True)
                record.write_text("{}")
                (directory / ".gitignore").write_text("target/\n")
                git("add", ".")
                git("commit", "--quiet", "-m", "reviewed fixture")
                reviewed = git("rev-parse", "HEAD")
                if mutation == "bookkeeping":
                    record.write_text('{"decision":"approved"}')
                elif mutation == "ignored":
                    (directory / "target").mkdir()
                    (directory / "target/output").write_text("local output")
                elif mutation == "untracked":
                    (directory / "new.java").write_text("unreviewed source")
                elif mutation == "rename":
                    git("mv", "product.java", "docs/reviews/mxc-implementation.md")
                elif mutation != "clean":
                    product.write_text("unreviewed change")
                    if mutation != "worktree":
                        git("add", "product.java")
                    if mutation == "commit":
                        git("commit", "--quiet", "-m", "unreviewed change")
                    if mutation == "restored-worktree":
                        product.write_text("reviewed source")
                if mutation in {"clean", "bookkeeping", "ignored"}:
                    module.require_reviewed_tree(reviewed)
                else:
                    with self.assertRaisesRegex(ValueError, "differs from the independently reviewed source"):
                        module.require_reviewed_tree(reviewed)


if __name__ == "__main__":
    unittest.main()
