"""Exercise change selection against the same Git objects CI compares."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import plan
from products import load_products


class ModulePlanTests(unittest.TestCase):
    def setUp(self):
        previous = Path.cwd()
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.addCleanup(os.chdir, previous)
        os.chdir(temporary.name)
        plan.git("init", "-q")
        plan.git("config", "user.name", "CI")
        plan.git("config", "user.email", "ci@example.invalid")
        plan.git("config", "commit.gpgsign", "false")
        self.write("LICENSE", "Example license")
        self.initial = self.commit()

    def write(self, path, data):
        path = Path(path)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(data, encoding="utf-8")

    def product(self, name, version="0-SNAPSHOT", dependency=None):
        dependencies = ""
        if dependency:
            dependencies = (
                "<dependencies><dependency><groupId>${project.groupId}</groupId>"
                f"<artifactId>{dependency}</artifactId><version>0.1.0</version>"
                "</dependency></dependencies>"
            )
        self.write(f"modules/{name}/pom.xml", (
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
            f"<groupId>{plan.GROUP}</groupId><artifactId>{name}</artifactId>"
            f"<version>{version}</version>{dependencies}</project>"
        ))

    def register_products(self, extra=""):
        poms = sorted(Path("modules").glob("*/pom.xml"))
        members = "".join(f"<module>{p.parent.as_posix()}</module>" for p in poms)
        self.write("products.json", json.dumps({p.parent.name: {"packages": [p.parent.name]} for p in poms}))
        self.write("pom.xml", (
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
            f"<modules>{members}</modules>{extra}</project>"
        ))

    def commit(self, register=True):
        if register and Path("modules").is_dir():
            self.register_products()
        plan.git("add", "-A")
        plan.git("commit", "-qm", "fixture")
        return plan.git("rev-parse", "HEAD").decode().strip()

    def test_new_product_and_full_check_use_only_committed_content(self):
        self.product("mxc")
        head = self.commit()
        self.product("mxc", "9.9.9")
        expected = {"modules": ["mxc"], "versions": {"mxc": "0-SNAPSHOT"}, "products": ["mxc"], "smoke": {}}
        self.assertEqual(expected, plan.plan(self.initial, head))
        self.assertEqual(expected, plan.plan(None, head, full=True))
        output = Path("step-output")
        with patch.dict(os.environ, GITHUB_OUTPUT=str(output)):
            stdout = subprocess.check_output([sys.executable, plan.__file__, self.initial], text=True)
        self.assertEqual(expected, {key: json.loads(stdout)[key] for key in expected})
        self.assertEqual("plan=" + stdout, output.read_text())

    def test_adding_a_reactor_member_preserves_unrelated_modules(self):
        self.product("first")
        base = self.commit()
        self.product("second")
        with self.assertRaisesRegex(ValueError, "Register these modules"):
            plan.plan(base, self.commit(register=False))
        added = self.commit()
        self.assertEqual(["second"], plan.plan(base, added)["modules"])
        self.register_products("<properties><example>shared</example></properties>")
        changed = self.commit(register=False)
        self.assertEqual(["first", "second"], plan.plan(added, changed)["modules"])

    def test_source_propagates_to_consumers_but_tests_do_not(self):
        self.product("mxc")
        self.product("client", dependency="mxc")
        self.product("app", dependency="client")
        self.product("unrelated")
        base = self.commit()
        self.write("modules/mxc/src/test/java/ExampleTest.java", "v1")
        tests = self.commit()
        self.assertEqual(["mxc"], plan.plan(base, tests)["modules"])
        self.write("modules/mxc/src/main/resources/README.md", "this is shipped")
        source = self.commit()
        self.assertEqual(["app", "client", "mxc"], plan.plan(tests, source)["modules"])

    def test_docs_infrastructure_and_shipped_license(self):
        self.product("first")
        self.product("second")
        base = self.commit()
        self.write("docs/design.md", "design")
        self.write("modules/first/README.md", "example")
        docs = self.commit()
        self.assertEqual([], plan.plan(base, docs)["modules"])
        self.write(".github/workflows/ci.yml", "verification")
        shared = self.commit()
        result = plan.plan(docs, shared)
        self.assertEqual(["first", "second"], result["modules"])
        self.write("LICENSE", "Updated license")
        self.assertEqual(["first", "second"], plan.plan(shared, self.commit())["modules"])

    def test_rename_and_deleted_product_select_both_owners_and_old_consumers(self):
        self.product("old")
        self.product("new")
        self.product("consumer", dependency="old")
        self.write("modules/old/src/main/resources/example file", "content")
        base = self.commit()
        target = Path("modules/new/src/main/resources/example file")
        target.parent.mkdir(parents=True)
        Path("modules/old/src/main/resources/example file").rename(target)
        moved = self.commit()
        self.assertEqual(["consumer", "new", "old"], plan.plan(base, moved)["modules"])
        Path("modules/old/pom.xml").unlink()
        removed = plan.plan(moved, self.commit())
        self.assertEqual(["consumer"], removed["modules"])

    def test_orphan_source_fails_closed(self):
        self.product("mxc", "0.1.0-SNAPSHOT")
        revision = self.commit()
        self.write("modules/orphan/src/main/resources/file", "no POM")
        with self.assertRaisesRegex(ValueError, "no owning product"):
            plan.plan(revision, self.commit())

    def test_product_registry_and_plan_support_multiple_packages(self):
        self.product("base")
        self.product("api", dependency="base")
        self.product("other")
        initial = self.commit()
        spec = {"packages": ["base", "api"], "smoke": {"api": "Example output"}}
        self.write("products.json", json.dumps({"example": spec, "other": {"packages": ["other"]}}))
        base = self.commit(register=False)
        self.assertEqual(["api", "base"], plan.plan(initial, base)["modules"])
        self.assertEqual(spec, load_products(base)["example"])
        self.write("modules/base/src/main/resources/input", "change")
        result = plan.plan(base, self.commit(register=False))
        self.assertEqual(["example"], result["products"])
        self.assertEqual({"api": "Example output"}, result["smoke"])
        self.assertEqual(["api", "base"], result["modules"])

    def test_registry_rejects_invalid_ownership_and_smoke_declarations(self):
        self.product("api")
        self.commit()
        for invalid in (
            {}, {"suite": {"packages": []}}, {"Suite!": {"packages": ["api"]}},
            {"suite": {"packages": ["missing"]}}, {"suite": {"packages": ["api", "api"]}},
            {"one": {"packages": ["api"]}, "two": {"packages": ["api"]}},
            {"suite": {"packages": ["api"], "smoke": {"other": "test"}}},
            {"suite": {"packages": ["api"], "smoke": {"api": "one\ntwo"}}},
        ):
            self.write("products.json", json.dumps(invalid))
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                load_products(self.commit(register=False))
        self.write("products.json", '{"suite":{"packages":["api"]},"suite":{"packages":["api"]}}')
        with self.assertRaisesRegex(ValueError, "Duplicate key"):
            load_products(self.commit(register=False))


if __name__ == "__main__":
    unittest.main()
