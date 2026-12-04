"""Check changelog baselines, changed package scope, authors and PR attribution."""

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import release_notes as notes


class ProductNotesTest(unittest.TestCase):
    def setUp(self):
        original = Path.cwd()
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.addCleanup(os.chdir, original)
        os.chdir(folder.name)
        self.git("init", "-q", "--initial-branch=main")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.git("config", "tag.gpgsign", "false")

    @staticmethod
    def git(*args):
        return subprocess.check_output(["git", *args], text=True).strip()

    def change(self, subject, *paths):
        for name in paths:
            path = Path(name)
            path.parent.mkdir(exist_ok=True, parents=True)
            path.write_text(subject)
        self.git("add", ".")
        self.git("commit", "-qm", subject)
        return self.git("rev-parse", "HEAD")

    def tag(self, tag):
        self.git("tag", "-am", "release", tag)

    def test_compares_only_against_earlier_published_versions_of_this_product_in_its_history(self):
        self.change("start", "LICENSE")
        self.tag("alpha/v1.2.0")
        self.tag("beta/v9.0.0")
        self.git("switch", "-qc", "other")
        self.change("off main", "CHANGELOG.md")
        self.tag("alpha/v1.11.0")
        self.git("switch", "-q", "main")
        self.change("release", "modules/a/pom.xml")
        for name in ("alpha/v1.10.0", "alpha/v1.12.0", "alpha/v1.13.0-rc1", "alpha/v2.0.0", "alpha/v1.14.0"):
            self.tag(name)
        published = {"alpha/v1.10.0", "alpha/v1.2.0", "alpha/v1.11.0", "beta/v9.0.0",
                     "alpha/v1.13.0-rc1", "alpha/v2.0.0"}
        self.assertEqual("alpha/v1.10.0", notes.previous_tag("alpha/v1.14.0", published))
        self.assertIsNone(notes.previous_tag("beta/v9.0.0", published))

    def test_first_release_and_partial_package_changes(self):
        self.change("old shared history", "LICENSE")
        self.change("a different product", "modules/b/pom.xml")
        initial = self.change("add first package", "modules/a/pom.xml")
        shared = self.change("update wrapper", "mvnw")
        second = self.change("add another package", "modules/extra/pom.xml")
        self.tag("alpha/v1.0.0")
        _, included = notes.scoped_history("alpha/v1.0.0", None, {"a", "extra"})
        self.assertEqual([initial, shared, second], [oid for oid, _, _ in included])

        self.change("unrelated changes", "modules/b/pom.xml")
        mixed = self.change("cross-product fix", "modules/b/pom.xml", "modules/extra/pom.xml")
        direct = self.change("direct <fix>", "modules/a/pom.xml")
        also_pr = self.change("followup", "modules/extra/pom.xml")
        self.tag("alpha/v1.0.1")

        def details(repository, oid):
            self.assertEqual("org/project", repository)
            pr = {"number": 42, "title": "Fix *core*", "author": {"login": "maintainer"}, "mergedAt": "now",
                  "mergeCommit": {"oid": mixed}, "baseRepository": {"nameWithOwner": "org/project"}}
            if oid in {mixed, also_pr}:
                return "@dev", [pr]
            self.assertEqual(oid, direct)
            return "@writer", [dict(pr, number=99, mergeCommit={"oid": initial}), dict(pr, number=100, mergedAt=None)]
        text = notes.render_notes("org/project", "alpha/v1.0.1", "alpha/v1.0.0", {"a", "extra"}, details)
        self.assertEqual(1, text.count("pull/42"))
        self.assertIn(r"Fix \*core\*", text)
        self.assertIn("direct &lt;fix&gt;", text)
        self.assertIn("@dev, @maintainer, @writer", text)
        self.assertNotIn("pull/99", text)
        self.assertNotIn("unrelated changes", text)

    def test_registry_edit_filters_by_product(self):
        def registration(**fields):
            return self.change(json.dumps(fields), "products.json")

        registration(beta={"packages": ["b"]})
        introduced = registration(alpha={"packages": ["a"]}, beta={"packages": ["b"]})
        registration(alpha={"packages": ["a"]}, beta={"packages": ["b", "c"]})
        renamed = registration(alpha={"packages": ["a", "other"]}, beta={"packages": ["b", "c"]})
        self.tag("alpha/v0.2.0")
        _, commits = notes.scoped_history("alpha/v0.2.0", None, {"a", "other"})
        self.assertEqual([introduced, renamed], [oid for oid, _, _ in commits])

    def test_merging_an_unrelated_branch_does_not_enter_product_notes(self):
        self.change("create product", "modules/a/pom.xml")
        self.tag("alpha/v0.1.0")
        self.git("switch", "-qc", "unrelated")
        self.change("update other package", "modules/b/pom.xml")
        self.git("switch", "-q", "main")
        relevant = self.change("change alpha", "modules/a/pom.xml")
        self.git("merge", "-q", "--no-ff", "unrelated", "-m", "promote unrelated")
        self.tag("alpha/v0.1.1")
        _, commits = notes.scoped_history("alpha/v0.1.1", "alpha/v0.1.0", {"a"})
        self.assertEqual([relevant], [oid for oid, _, _ in commits])

    def test_commit_details_follows_pages_and_handles_unlinked_authors(self):
        page = {"data": {"repository": {"object": {"author": {"name": "A [dev]", "user": None},
                                                   "associatedPullRequests": {"nodes": [{"number": 1}]}}}}}
        with patch.object(notes, "output", return_value=json.dumps([page, page])) as api:
            author, pulls = notes.commit_details("org/repo", "1" * 40)
        self.assertEqual(r"A \[dev\]", author)
        self.assertEqual([{"number": 1}, {"number": 1}], pulls)
        self.assertIn("--paginate", api.call_args.args)
