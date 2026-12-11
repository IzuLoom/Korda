"""Regress actual formal controls without requiring prior product acceptance."""

import importlib.util
import hashlib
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

    def test_recorded_integration_must_be_a_commit_in_the_reviewed_history(self):
        owner = self.owner()
        if owner is None:
            return
        record = json.loads((ROOT / "docs/reviews/mxc-implementation.json").read_text())
        record["decision"] = "pending"
        foundation = next(row for row in record["gates"] if row["check"] == "mxc-foundation")
        integrated = foundation["mergeCommit"]

        def revision(name):
            return subprocess.check_output(["git", "rev-parse", name], cwd=ROOT, text=True).strip()

        cases = (
            (None, "f" * 40, "integration commit for mxc-foundation"),
            (None, revision("HEAD:AGENTS.md"), "integration commit for mxc-foundation"),
            (revision(integrated + "^"), integrated, "integration commit for mxc-foundation"),
            ("f" * 40, integrated, "recorded review commit"),
        )
        with tempfile.TemporaryDirectory(prefix="mxc-review-history-") as temporary:
            path = Path(temporary) / "review.json"
            for reviewed, integration, message in cases:
                with self.subTest(reviewed=reviewed, integration=integration):
                    record["reviewedCommit"] = reviewed
                    foundation["mergeCommit"] = integration
                    path.write_text(json.dumps(record))
                    result = self.invoke(owner, path, consistency=True)
                    self.assertEqual(1, result.returncode, result.stdout + result.stderr)
                    self.assertIn(message, result.stderr)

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

    def test_r08_scoped_disposition_needs_both_candidate_gates(self):
        owner = self.owner()
        if owner is None:
            return
        spec = importlib.util.spec_from_file_location("mxc_review_scope_control", owner)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        candidate = "a" * 64
        required = ["mxc-streams", "mxc-performance"]
        finding = {
            "id": "MXC-R08", "requiredFor": "promotion", "disposition": "open",
            "owner": "implementer", "reviewer": "independent reviewer", "retestCondition": "Replay the observation",
            "integrationAssessment": {
                "reviewer": "independent reviewer", "severity": "high", "contractBasis": "C03 and C07",
                "observation": "First post-exhaustion query stalled", "reopenCondition": "Required control stalls",
                "candidateSha256": candidate, "requiredChecks": required,
            },
        }
        reviews = [{"finding": "MXC-R08", "owner": "implementer", "reviewer": "independent reviewer",
                    "candidateSha256": candidate, "observationSha256": "b" * 64}]
        gates = {name: {"status": "accepted", "lanes": [{"candidateSha256": candidate}]} for name in required}
        self.assertFalse(module.finding_blocks(finding, "local-linux-integration", candidate, reviews, gates))
        self.assertTrue(module.finding_blocks(finding, "release", candidate, reviews, gates))
        for omitted in required:
            with self.subTest(omitted=omitted):
                gates[omitted]["lanes"][0]["candidateSha256"] = "c" * 64
                self.assertTrue(module.finding_blocks(finding, "local-linux-integration", candidate, reviews, gates))
                finding["integrationAssessment"]["requiredChecks"] = [name for name in required if name != omitted]
                with self.assertRaisesRegex(ValueError, "MXC-R08 requires candidate evidence"):
                    module.finding_blocks(finding, "local-linux-integration", candidate, reviews, gates)
                finding["integrationAssessment"]["requiredChecks"] = required
                gates[omitted]["lanes"][0]["candidateSha256"] = candidate

        stamped = "d" * 64
        for gate in gates.values():
            gate["lanes"][0]["candidateSha256"] = stamped
        anchors = {name: "e" * 64 for name in ("observedBuildLogSha256", "observedImageSha256",
                                               "behaviorInputsSha256", "buildCommandSha256")}
        reviews[0].update(anchors)
        audit = dict(anchors, observedCandidateSha256=candidate, assessedCandidateSha256=stamped,
                     observationSha256=reviews[0]["observationSha256"], entryComparisonSha256="f" * 64,
                     result="version-stamp-only")
        def audit_hash():
            return hashlib.sha256(json.dumps(audit, sort_keys=True, separators=(",", ":")).encode()).hexdigest()

        stamped_review = {"finding": "MXC-R08", "reviewer": "independent reviewer", "owner": "implementer",
                          "candidateSha256": stamped, "versionStampReview": audit, "auditSha256": audit_hash()}

        def blocks(profile="local-linux-integration"):
            return module.finding_blocks(finding, profile, stamped, reviews, gates)

        self.assertTrue(blocks())
        reviews.append(stamped_review)
        self.assertFalse(blocks())
        self.assertTrue(blocks("release"))
        gates["mxc-streams"]["lanes"][0]["candidateSha256"] = candidate
        self.assertTrue(blocks())
        gates["mxc-streams"]["lanes"][0]["candidateSha256"] = stamped
        for key in ("entryComparisonSha256", "observationSha256", "buildCommandSha256", "observedCandidateSha256"):
            with self.subTest(field=key):
                original = audit.pop(key)
                self.assertTrue(blocks())
                audit[key] = original
        stamped_review["auditSha256"] = "1" * 64
        self.assertTrue(blocks())
        audit["behaviorInputsSha256"] = "2" * 64
        stamped_review["auditSha256"] = audit_hash()
        self.assertTrue(blocks())

    def test_named_observation_remains_linked_after_finding_is_fixed(self):
        owner = self.owner()
        if owner is None:
            return
        record = json.loads((ROOT / "docs/reviews/mxc-implementation.json").read_text())
        record["decision"] = "pending"
        observation = dict(record["independentReviews"][0], finding="review-link-fixture")
        record["independentReviews"].append(observation)
        finding = {"id": observation["finding"], "reviewer": observation["reviewer"], "owner": observation["owner"],
                   "problem": "Synthetic observation", "disposition": "fixed", "fix": "Fixture correction",
                   "revalidation": "Independent fixture replay"}
        record["findings"].append(finding)
        with tempfile.TemporaryDirectory(prefix="mxc-review-link-") as temporary:
            path = Path(temporary) / "record.json"
            path.write_text(json.dumps(record))
            linked = self.invoke(owner, path, consistency=True)
            self.assertEqual(0, linked.returncode, linked.stderr)
            record["findings"].remove(finding)
            path.write_text(json.dumps(record))
            orphan = self.invoke(owner, path, consistency=True)
            self.assertEqual(1, orphan.returncode, orphan.stdout + orphan.stderr)
            self.assertIn("Independent review refers to an unrecorded finding: review-link-fixture", orphan.stderr)

    def test_review_identity_checks_index_worktree_and_rename_sources(self):
        owner = self.owner()
        if owner is None:
            return
        spec = importlib.util.spec_from_file_location("mxc_review_identity_control", owner)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        for mutation in ("clean", "bookkeeping", "ignored", "worktree", "index", "commit", "untracked",
                         "restored-worktree", "restored-index-after-commit", "rename"):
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
                    if mutation in {"commit", "restored-index-after-commit"}:
                        git("commit", "--quiet", "-m", "unreviewed change")
                    if mutation in {"restored-worktree", "restored-index-after-commit"}:
                        product.write_text("reviewed source")
                    if mutation == "restored-index-after-commit":
                        git("add", "product.java")
                if mutation in {"clean", "bookkeeping", "ignored"}:
                    module.require_reviewed_tree(reviewed)
                else:
                    with self.assertRaisesRegex(ValueError, "differs from the independently reviewed source"):
                        module.require_reviewed_tree(reviewed)

    def test_local_rehearsal_retries_from_a_fresh_reviewed_checkout(self):
        source = ROOT / "eng/release/rehearse.py"
        if not source.is_file():
            self.assertFalse((ROOT / "eng/release/check.py").is_file(),
                             "The release acceptance driver requires its rehearsal implementation")
            return
        self.assertTrue((ROOT / "eng/release/check.py").is_file(),
                        "The rehearsal implementation requires its registered release driver")
        spec = importlib.util.spec_from_file_location("mxc_rehearsal_control", source)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory(prefix="mxc-rehearsal-retry-") as temporary:
            previous = Path(temporary) / "previous"
            worktrees = []
            try:
                checkout, identity = module.prepare_checkout("HEAD", "0.2.0", previous)
                worktrees.append(checkout)
                leftovers = ("src/main/resources/local-debug.txt", "src/main/resources/ignored.class",
                             "target/classes/stale-output.txt")
                for relative in leftovers:
                    file = checkout / "modules/mxc" / relative
                    file.parent.mkdir(parents=True, exist_ok=True)
                    file.write_bytes(b"previous attempt")
                with self.assertRaisesRegex(ValueError, "empty --output"):
                    module.prepare_checkout("HEAD", "0.2.0", previous)
                fresh, retry = module.prepare_checkout("HEAD", "0.2.0", None)
                worktrees.append(fresh)
                self.assertEqual(identity, retry)
                for relative in leftovers:
                    self.assertEqual(b"previous attempt", (checkout / "modules/mxc" / relative).read_bytes())
                    self.assertFalse((fresh / "modules/mxc" / relative).exists())
            finally:
                for tree in worktrees:
                    subprocess.run(["git", "worktree", "remove", "--force", str(tree)], cwd=ROOT, check=True)
                    (tree.parent / "candidate-inputs.json").unlink()
                    tree.parent.rmdir()


if __name__ == "__main__":
    unittest.main()
