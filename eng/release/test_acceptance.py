"""Exercise the boundary between a stamped local cohort and full release readiness."""

import contextlib
from datetime import datetime
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import check
from runtimes import RUNTIME_SETS


class ReleaseCohortTests(unittest.TestCase):
    def test_staged_pom_is_the_versioned_copy_of_reviewed_source(self):
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=check.ROOT, text=True).strip()
        source = subprocess.check_output(["git", "show", commit + ":modules/mxc/pom.xml"], cwd=check.ROOT)
        stamped = check.materialize(source, "mxc", ["mxc"], "0.2.0")
        with tempfile.TemporaryDirectory() as temporary:
            staged = Path(temporary) / "mxc-0.2.0.pom"
            staged.write_bytes(stamped)
            check.verify_candidate_pom(staged, commit, "0.2.0")
            for alternate in (source, stamped + b"\n"):
                with self.subTest(stagedBytes=len(alternate)):
                    staged.write_bytes(alternate)
                    with self.assertRaisesRegex(ValueError, "staged consumer POM"):
                        check.verify_candidate_pom(staged, commit, "0.2.0")

    def test_receipt_names_stable_product(self):
        def version(product, version):
            return check.release_version({"candidateVersion": version, "product": product})

        product = "io.github.izuloom.korda:mxc"
        self.assertEqual("0.2.0", version(product, "0.2.0"))
        for name, identifier in ((product, "0-SNAPSHOT"), (product, "0.1.0"),
                                 (product, "../0.2.0"), (product + "-dev", "0.2.0")):
            with self.subTest(product=name, version=identifier), self.assertRaisesRegex(ValueError, "stable MXC SDK"):
                version(name, identifier)

    def test_receipt_and_sidecar_timestamps_belong_to_the_reviewed_git_commit(self):
        source, epoch_text = subprocess.check_output(
            ["git", "show", "-s", "--format=%H %ct", "HEAD", "--"], cwd=check.ROOT, text=True).split()
        epoch = int(epoch_text)
        receipt = {"sourceCommit": source, "sourceDateEpoch": epoch}
        with patch.dict(os.environ, {"SOURCE_DATE_EPOCH": str(epoch - 1)}):
            timestamp = check.reviewed_sbom_timestamp(receipt)
            self.assertTrue(timestamp.endswith("Z"))
            self.assertEqual(epoch, datetime.fromisoformat(timestamp.replace("Z", "+00:00")).timestamp())
            for stale in (epoch - 1, epoch_text, float(epoch), True, None):
                with self.subTest(epoch=stale), self.assertRaisesRegex(ValueError, "sourceDateEpoch"):
                    check.reviewed_sbom_timestamp({**receipt, "sourceDateEpoch": stale})

        with tempfile.TemporaryDirectory() as temporary:
            for name in ("maven-product", *("native-" + runtime for runtime in RUNTIME_SETS["all"])):
                path = Path(temporary) / (name + ".cdx.json")
                with self.subTest(sidecar=name):
                    current = {"metadata": {"timestamp": timestamp}}
                    path.write_text(json.dumps(current))
                    item = {"path": str(path), "sha256": check.sha256(path)}
                    self.assertEqual(current, check.load_reviewed_sbom(name, item, timestamp))
                    path.write_text(json.dumps({"metadata": {"timestamp": "1970-01-01T00:00:01Z"}}))
                    with self.assertRaisesRegex(ValueError, "changed after release inventory"):
                        check.load_reviewed_sbom(name, item, timestamp)
                    item["sha256"] = check.sha256(path)
                    with self.assertRaisesRegex(ValueError, "SBOM timestamp.*" + name):
                        check.load_reviewed_sbom(name, item, timestamp)

    def test_requested_release_source_allows_only_review_bookkeeping(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)

            def git(*args):
                return subprocess.check_output(["git", "-c", "user.name=Local release fixture",
                                                "-c", "user.email=fixture@example.invalid", "-c", "commit.gpgsign=false",
                                                *args], cwd=root, text=True).strip()

            git("init", "--quiet", "--initial-branch=mxc")
            product = root / "product"
            product.write_text("reviewed")
            (root / ".gitignore").write_text("target/\n")
            git("add", ".")
            git("commit", "--quiet", "-m", "original")
            receipt = {"sourceCommit": git("rev-parse", "HEAD"), "candidateVersion": "0.2.0"}
            env = {"MXC_RELEASE_SOURCE": receipt["sourceCommit"], "MXC_RELEASE_SOURCE_ROOT": str(root),
                   "MXC_RELEASE_PRODUCT": "mxc", "MXC_RELEASE_VERSION": "0.2.0"}
            check.verify_requested_source(receipt, env)
            with self.assertRaisesRegex(ValueError, "product, version and source"):
                check.verify_requested_source(receipt, {**env, "MXC_RELEASE_VERSION": "0.3.0"})
            record = root / "docs/reviews/mxc-implementation.json"
            record.parent.mkdir(parents=True)
            record.write_text("{}")
            git("add", ".")
            git("commit", "--quiet", "-m", "record")
            with self.assertRaisesRegex(ValueError, "requested release checkout"):
                check.verify_requested_source(receipt, env)
            env["MXC_RELEASE_SOURCE"] = git("rev-parse", "HEAD")
            check.verify_requested_source(receipt, env)

            record.write_text("staged review")
            git("add", "--", str(record))
            record.write_text("working review")
            record.with_suffix(".md").write_text("untracked review")
            build = root / "target"
            build.mkdir()
            (build / "output.jar").write_bytes(b"ignored")
            check.verify_requested_source(receipt, env)

            product.write_text("changed")
            with self.assertRaisesRegex(ValueError, "changes the reviewed product"):
                check.verify_requested_source(receipt, env)
            git("add", "product")
            product.write_text("reviewed")
            with self.assertRaisesRegex(ValueError, "changes the reviewed product"):
                check.verify_requested_source(receipt, env)
            git("restore", "--staged", "--worktree", "product")
            untracked = root / ("verification input with spaces" if os.name == "nt" else "verification input\nwith newline")
            untracked.write_text("unreviewed")
            with self.assertRaisesRegex(ValueError, "changes the reviewed product"):
                check.verify_requested_source(receipt, env)
            untracked.unlink()
            check.verify_requested_source(receipt, env)

            product.write_text("changed")
            git("commit", "--quiet", "-am", "unreviewed change")
            env["MXC_RELEASE_SOURCE"] = git("rev-parse", "HEAD")
            with self.assertRaisesRegex(ValueError, "changes the reviewed product"):
                check.verify_requested_source(receipt, env)
            git("restore", "--source", receipt["sourceCommit"], "--staged", "--worktree", "product")
            with self.assertRaisesRegex(ValueError, "changes the reviewed product"):
                check.verify_requested_source(receipt, env)

    def test_unsigned_local_rehearsal_and_full_release_have_distinct_outcomes(self):
        with contextlib.redirect_stdout(io.StringIO()) as status:
            self.assertEqual([], check.signature_requirements(None, None, True, None, {}, ""))
        self.assertIn("PENDING publication readiness", status.getvalue())
        with tempfile.TemporaryDirectory() as temporary:
            supplied = Path(temporary) / "supplied"
            supplied.write_bytes(b"presence control")
            missing = supplied.with_name("missing")
            for local, bundle, keyring in ((False, None, None), (True, supplied, None), (True, None, supplied)):
                with self.subTest(local=local, bundle=bundle, keyring=keyring):
                    pending = check.signature_requirements(bundle, keyring, local, None, {}, "")
                    self.assertEqual(1, len(pending))
                    self.assertIn("Detached signatures", pending[0])
            for local in (False, True):
                for bundle, keyring in ((missing, missing), (missing, None), (None, missing)):
                    with self.subTest(local=local, bundle=bundle, keyring=keyring), self.assertRaises(FileNotFoundError):
                        check.signature_requirements(bundle, keyring, local, None, {}, "")



if __name__ == "__main__":
    unittest.main()
