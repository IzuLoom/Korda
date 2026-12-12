"""Validate product release events against annotated tags in a temporary origin."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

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
        self.git("config", "advice.nestedTag", "false")
        self.git("remote", "add", "origin", "../origin.git")
        packages = ["api", "engine", "tool"]
        products = {"suite": {"packages": ["engine", "api"], "smoke": {"api": "OK"}}, "other": {"packages": ["tool"]}}
        Path("products.json").write_text(json.dumps(products))
        header = '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
        members = "".join(f"<module>modules/{p}</module>" for p in packages)
        Path("pom.xml").write_text(header + f"<modules>{members}</modules></project>")
        for package in packages:
            folder = Path("modules", package)
            folder.mkdir(parents=True)
            (folder / "pom.xml").write_text(header + "<groupId>io.github.izuloom.korda</groupId>"
                                           f"<artifactId>{package}</artifactId><version>0-SNAPSHOT</version></project>")
        self.commit = self.new_commit()
        self.git("push", "-q", "origin", "main")
        self.tag = "suite/v0.1.0"
        self.ref = "refs/tags/" + self.tag
        self.oid = self.annotate(self.tag)
        self.push = {"ref": self.ref, "before": "0" * 40, "after": self.oid, "sha": self.commit, "tag_oid": self.oid,
                     "created": True, "deleted": False, "forced": False}

    git = staticmethod(release_tag.git)

    def new_commit(self):
        self.git("add", "-A")
        self.git("commit", "--allow-empty", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def annotate(self, name, target="HEAD"):
        self.git("tag", "-am", name, name, target)
        self.git("push", "-q", "origin", "refs/tags/" + name)
        return self.git("rev-parse", "refs/tags/" + name)

    def forward(self, fields=None, pin=None):
        event = {"action": "product-tag-pushed", "client_payload": {"push": dict(self.push, **(fields or {}))}}
        return release_tag.check("refs/heads/main", self.git("rev-parse", "HEAD"), event, pin, kind="repository_dispatch")

    def dispatch(self, product="suite", version="0.1.0", prepare=False, pin=None, ref="refs/heads/main", sha=None):
        event = {"ref": ref.removeprefix("refs/heads/"), "inputs": {"product": product, "version": version}}
        return release_tag.check(ref, sha or self.commit, event, pin, kind="workflow_dispatch", prepare=prepare)

    def test_source_selection_binds_the_approved_tag_and_triggering_history(self):
        tip = self.new_commit()
        self.git("push", "-q", "origin", "main")
        result = self.forward(pin=self.oid)
        source = dict(product="suite", version="0.1.0", commit=self.commit, tag_oid=self.oid, trigger=tip)
        release_tag.check_source(result, **source)
        for field, value in (("commit", tip), ("tag_oid", ""), ("tag_oid", tip), ("version", "1.0.1"),
                             ("product", "other"), ("trigger", self.commit)):
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                release_tag.check_source(result, **{**source, field: value})
        self.git("switch", "--quiet", "--detach", self.commit)
        future = {**result, "commit": tip}
        with self.assertRaises(subprocess.CalledProcessError):
            release_tag.check_source(future, **{**source, "commit": tip, "trigger": self.commit})

    def test_forwarded_push_uses_tagged_catalog_and_commit_even_after_main_changes(self):
        registry = json.loads(Path("products.json").read_text())
        registry["successor"] = registry.pop("suite")
        Path("products.json").write_text(json.dumps(registry))
        tip = self.new_commit()
        self.git("push", "-q", "origin", "main")
        self.assertNotEqual(tip, self.commit)
        for sha, after in ((self.commit, self.oid), (self.oid, self.commit), (self.commit, self.commit)):
            result = self.forward({"sha": sha, "after": after}, self.oid)
            self.assertEqual({"product": "suite", "tag": self.tag, "version": "0.1.0", "tag_oid": self.oid,
                              "commit": self.commit, "packages": ["engine", "api"], "smoke": {"api": "OK"}}, result)

    def test_workflow_outputs_are_usable_json_and_pin_both_events_to_same_tag(self):
        event = {"ref": "main", "inputs": {"product": "suite", "version": "0.1.0"}}
        Path("event.json").write_text(json.dumps(event))
        output = Path("outputs")
        env = dict(os.environ, GITHUB_REF="refs/heads/main", GITHUB_SHA=self.commit, GITHUB_EVENT_NAME="workflow_dispatch",
                   GITHUB_EVENT_PATH="event.json", GITHUB_OUTPUT=str(output), EXPECTED_TAG_OID=self.oid)
        data = json.loads(subprocess.check_output([sys.executable, release_tag.__file__, "check"], env=env, text=True))
        self.assertEqual(self.forward(), data)
        values = dict(line.split("=", 1) for line in output.read_text().splitlines())
        self.assertEqual(self.oid, values["tag_oid"])
        self.assertEqual(data["packages"], json.loads(values["packages"]))
        self.assertEqual(data["smoke"], json.loads(values["smoke"]))

    def test_dispatch_creates_one_annotated_tag_and_reuses_it(self):
        ref = "refs/tags/other/v0.1.0"  # An independent product can use the same version.
        with self.assertRaisesRegex(ValueError, "annotated"):
            self.dispatch("other")
        self.assertEqual({}, release_tag.remote_tag(ref))
        first = self.dispatch("other", prepare=True)
        self.assertEqual(["tool"], first["packages"])
        self.assertEqual(self.commit, release_tag.remote_tag(ref)[ref + "^{}"])
        self.assertEqual(first, self.dispatch("other", prepare=True))
        self.assertEqual(first, self.dispatch("other", pin=first["tag_oid"]))
        self.assertEqual(self.oid, release_tag.remote_tag(self.ref)[self.ref])
        advanced = self.new_commit()
        self.git("push", "-q", "origin", "main")
        with self.assertRaisesRegex(ValueError, "exact selected commit"):
            self.dispatch("other", prepare=True, sha=advanced)
        self.assertEqual(first["tag_oid"], release_tag.remote_tag(ref)[ref])

    def test_invalid_or_unqualified_tag_and_events_are_rejected(self):
        for tag in ("v0.1.0", "suite/0.1.0", "suite/v0.1", "suite/v01.2.3", "suite/v1.0.0-rc1",
                    "suite/v1.0.0+foo", "suite/v١.٢.٣", "Suite/v1.2.3", "suite/sub/v1.2.3"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "MAJOR.MINOR.PATCH"):
                self.forward({"ref": "refs/tags/" + tag})
        for fields in ({"created": False}, {"forced": True}, {"deleted": True}, {"before": self.commit},
                       {"ref": "refs/heads/main"}, {"tag_oid": self.commit}, {"after": "1" * 40}, {"sha": "2" * 40}):
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                self.forward(fields)
        with self.assertRaises(ValueError):
            self.dispatch(ref="refs/heads/feature", prepare=True)
        for product, version in (("unknown", "0.4.0"), ("suite", "v1.2.3"), ("bad/other", "0.1.0")):
            with self.subTest(product=product, version=version), self.assertRaises(ValueError):
                self.dispatch(product, version, prepare=True)
        self.assertEqual({}, release_tag.remote_tag("refs/tags/unknown/v0.4.0"))

    def test_lightweight_nested_and_aliased_tags_are_rejected(self):
        self.git("tag", "suite/v1.0.0")
        self.git("push", "-q", "origin", "refs/tags/suite/v1.0.0")
        self.annotate("suite/v2.0.0", self.ref)
        self.git("update-ref", "refs/tags/suite/v3.0.0", self.oid)
        self.git("push", "-q", "origin", "refs/tags/suite/v3.0.0")
        for version in ("1.0.0", "2.0.0", "3.0.0"):
            with self.subTest(version=version), self.assertRaises(ValueError):
                self.dispatch(version=version, prepare=True)

    def test_replaced_annotation_and_unmerged_commit_are_rejected(self):
        self.git("tag", "-fam", "different annotation", self.tag)
        self.git("push", "-qf", "origin", self.ref)
        with self.assertRaisesRegex(ValueError, "triggering push"):
            self.forward()
        with self.assertRaisesRegex(ValueError, "verified annotation"):
            self.dispatch(pin=self.oid)
        self.git("checkout", "-qb", "feature")
        revision = self.new_commit()
        with self.assertRaisesRegex(ValueError, "already belong to origin/main"):
            self.dispatch(version="1.0.0", prepare=True, sha=revision)
        self.assertEqual({}, release_tag.remote_tag("refs/tags/suite/v1.0.0"))
        oid = self.annotate("suite/v1.0.1")
        with self.assertRaisesRegex(ValueError, "already belong to origin/main"):
            self.forward({"ref": "refs/tags/suite/v1.0.1", "after": oid, "sha": revision, "tag_oid": oid})


if __name__ == "__main__":
    unittest.main()
