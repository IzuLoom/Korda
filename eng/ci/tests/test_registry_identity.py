"""Real Git changes cannot remove fixed Plan checks from either event tree."""

import copy
import os
from pathlib import Path
import pprint
import subprocess
import sys
import tempfile
import unittest

CI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CI))
import plan
import registry


class RegistryIdentityTests(unittest.TestCase):
    def setUp(self):
        previous = Path.cwd()
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.addCleanup(os.chdir, previous)
        self.root = Path(temporary.name)
        os.chdir(self.root)
        self.git("init", "-q", "-b", "mxc")
        self.git("config", "user.name", "CI")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.write("pom.xml", '<project xmlns="http://maven.apache.org/POM/4.0.0"><modules><module>modules/mxc</module></modules></project>')
        self.write("modules/mxc/pom.xml", '<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>io.github.izuloom.korda</groupId><artifactId>mxc</artifactId><version>0-SNAPSHOT</version></project>')
        self.write("products.json", '{"mxc":{"packages":["mxc"]}}')
        for path in registry.BOOTSTRAP_JAVA_SHA256:
            fixture = CI / "tests/data/bootstrap-metadata" / (Path(path).name + ".txt")
            self.write(path, fixture.read_text())
        self.write("tests/errors/check.py", "# Scheduling fixture, never product evidence.\n")
        self.write_registry(registry.CHECKS, registry.PATH_RULES)
        self.base = self.commit()
        self.git("update-ref", "refs/remotes/origin/mxc", self.base)

    def git(self, *args):
        return subprocess.check_output(["git", *args], text=True).strip()

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def write_registry(self, checks, rules):
        values = {"CHECKS": checks, "PATH_RULES": rules,
                  "MACHINES": registry.MACHINES, "BACKENDS": registry.BACKENDS}
        self.write("eng/ci/registry.py", "\n".join(
            name + " = " + pprint.pformat(value) for name, value in values.items()) + "\n")

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-qm", "registry identity fixture")
        return self.git("rev-parse", "HEAD")

    def remove_errors(self, *, rename=False):
        checks = copy.deepcopy(registry.CHECKS)
        removed = checks.pop("mxc-errors")
        for spec in checks.values():
            spec["dependencies"] = [name for name in spec["dependencies"] if name != "mxc-errors"]
        rules = [(pattern, [name for name in owners if name != "mxc-errors"])
                 for pattern, owners in registry.PATH_RULES]
        (self.root / "tests/errors/check.py").unlink()
        if rename:
            checks["mxc-errors-renamed"] = removed
            checks["mxc-errors-renamed"]["driver"] = "tests/renamed/check.py"
            self.write("tests/renamed/check.py", "# Scheduling fixture, never product evidence.\n")
        self.write_registry(checks, rules)
        return self.commit()

    def assert_rejected(self, base, head, *, event):
        with self.assertRaisesRegex(ValueError, "retain all 29 Plan check identities.*mxc-errors"):
            plan.plan_checks(base, head, event=event)

    def test_removed_handler_and_check_rejected_in_pr(self):
        self.assert_rejected(self.base, self.remove_errors(), event="pull_request")

    def test_removed_handler_and_check_rejected_on_first_push(self):
        self.assert_rejected(None, self.remove_errors(), event="push")

    def test_renamed_handler_and_check_rejected_in_pr(self):
        self.assert_rejected(self.base, self.remove_errors(rename=True), event="pull_request")

    def test_renamed_handler_and_check_rejected_on_first_push(self):
        self.assert_rejected(None, self.remove_errors(rename=True), event="push")

    def test_restoring_check_does_not_hide_invalid_pr_base_registry(self):
        invalid_base = self.remove_errors()
        self.write_registry(registry.CHECKS, registry.PATH_RULES)
        self.assert_rejected(invalid_base, self.commit(), event="pull_request")

    def test_first_push_validates_actual_origin_mxc_registry(self):
        invalid_base = self.remove_errors()
        self.git("update-ref", "refs/remotes/origin/mxc", invalid_base)
        self.write_registry(registry.CHECKS, registry.PATH_RULES)
        self.assert_rejected(None, self.commit(), event="push")

    def test_unknown_check_id_is_rejected(self):
        checks = copy.deepcopy(registry.CHECKS)
        checks["mxc-unplanned"] = copy.deepcopy(checks["mxc-errors"])
        self.write_registry(checks, registry.PATH_RULES)
        with self.assertRaisesRegex(ValueError, "unknown=.*mxc-unplanned"):
            plan.plan_checks(self.base, self.commit(), event="pull_request")


if __name__ == "__main__":
    unittest.main()
