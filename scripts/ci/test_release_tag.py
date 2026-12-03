"""Validate release events against real annotated tags in a temporary origin."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import release_tag


class ReleaseTagTests(unittest.TestCase):
    def setUp(self):
        previous = Path.cwd()
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.addCleanup(os.chdir, previous)
        os.chdir(temporary.name)
        self.git("init", "--bare", "--quiet", "--initial-branch=main", "origin.git")
        self.git("init", "--quiet", "--initial-branch=main", "source")
        os.chdir("source")
        self.git("config", "user.name", "CI")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.git("config", "tag.gpgsign", "false")
        self.git("remote", "add", "origin", "../origin.git")
        self.commit = self.new_commit()
        self.git("push", "-q", "origin", "main")
        self.ref = "refs/tags/v0.1.0"
        self.tag_oid = self.annotate("v0.1.0")
        self.event = {
            "ref": self.ref, "before": "0" * 40, "after": self.tag_oid,
            "created": True, "deleted": False, "forced": False,
        }

    @staticmethod
    def git(*args):
        return release_tag.git(*args)

    def new_commit(self):
        self.git("commit", "--allow-empty", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def annotate(self, name, target="HEAD"):
        self.git("tag", "-am", name, name, target)
        self.git("push", "-q", "origin", "refs/tags/" + name)
        return self.git("rev-parse", "refs/tags/" + name)

    def test_exact_github_outputs_for_tag_on_main_history(self):
        self.new_commit()
        self.git("push", "-q", "origin", "main")
        self.git("checkout", "-q", "--detach", self.commit)
        for sha, after in ((self.commit, self.tag_oid), (self.tag_oid, self.commit), (self.commit, self.commit)):
            with self.subTest(sha=sha, after=after):
                Path("event.json").write_text(json.dumps(dict(self.event, after=after)))
                output = Path("step-output")
                output.write_text("")
                env = dict(os.environ, GITHUB_EVENT_NAME="push", GITHUB_EVENT_PATH="event.json",
                           GITHUB_REF=self.ref, GITHUB_SHA=sha, GITHUB_OUTPUT=str(output),
                           EXPECTED_TAG_OID=self.tag_oid)
                stdout = subprocess.check_output([sys.executable, release_tag.__file__, "check"], env=env, text=True)
                info = {"version": "0.1.0", "tag_oid": self.tag_oid, "commit": self.commit}
                self.assertEqual(info, json.loads(stdout))
                self.assertEqual(info, dict(line.split("=", 1) for line in output.read_text().splitlines()))

    def test_ref_format_event_and_checkout_must_match(self):
        for name in ("0.1.0", "v0.1", "v01.2.3", "v1.2.3-rc1", "v1.2.3+build", "v1.x.2", "v١.٢.٣"):
            ref = "refs/tags/" + name
            with self.subTest(tag=name), self.assertRaisesRegex(ValueError, "MAJOR.MINOR.PATCH"):
                release_tag.check(ref, self.commit, dict(self.event, ref=ref))
        for fields in ({"created": False}, {"forced": True}, {"deleted": True}, {"before": self.commit},
                       {"ref": "refs/heads/main"}, {"after": "1" * 40}):
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                release_tag.check(self.ref, self.commit, dict(self.event, **fields))
        with self.assertRaisesRegex(ValueError, "triggering push"):
            release_tag.check(self.ref, "1" * 40, self.event)
        self.new_commit()
        with self.assertRaisesRegex(ValueError, "exact tagged commit"):
            release_tag.check(self.ref, self.commit, self.event)

    def test_lightweight_nested_and_aliased_tags_are_rejected(self):
        self.git("tag", "v1.0.0")
        self.git("push", "-q", "origin", "refs/tags/v1.0.0")
        self.annotate("v2.0.0", self.ref)
        self.git("update-ref", "refs/tags/v3.0.0", self.tag_oid)
        self.git("push", "-q", "origin", "refs/tags/v3.0.0")
        for name in ("v1.0.0", "v2.0.0", "v3.0.0"):
            ref = "refs/tags/" + name
            with self.subTest(name=name), self.assertRaises(ValueError):
                release_tag.check(ref, self.commit, dict(self.event, ref=ref, after=self.commit))

    def test_origin_tag_moved_after_checkout_and_after_review(self):
        # Replace only the remote annotation, keeping the same target commit.
        self.git("tag", "-fam", "new annotation", "v0.1.0")
        self.git("push", "-qf", "origin", self.ref)
        updated = self.git("rev-parse", self.ref)
        self.git("update-ref", self.ref, self.tag_oid)
        with self.assertRaisesRegex(ValueError, "unchanged"):
            release_tag.check(self.ref, self.commit, self.event)
        self.git("update-ref", self.ref, updated)
        with self.assertRaisesRegex(ValueError, "verified annotation"):
            release_tag.check(self.ref, self.commit, dict(self.event, after=self.commit), self.tag_oid)
        with self.assertRaisesRegex(ValueError, "triggering push"):
            release_tag.check(self.ref, self.commit, self.event)

    def test_tag_on_unmerged_commit_is_rejected(self):
        self.git("checkout", "-qb", "feature")
        revision = self.new_commit()
        self.annotate("v1.0.1")
        ref = "refs/tags/v1.0.1"
        with self.assertRaisesRegex(ValueError, "already belong to origin/main"):
            release_tag.check(ref, revision, dict(self.event, ref=ref, after=revision))


if __name__ == "__main__":
    unittest.main()
