"""Real-Git regression cases for staged source/dependency routing and event bounds."""

import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

CI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CI))
import checks
import plan
import registry
import run


class RoutingTests(unittest.TestCase):
    def setUp(self):
        self.previous = Path.cwd()
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.addCleanup(os.chdir, self.previous)
        self.root = Path(temp.name)
        os.chdir(self.root)
        self.git("init", "-q", "-b", "mxc")
        self.git("config", "user.name", "CI")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.write("pom.xml", '<project xmlns="http://maven.apache.org/POM/4.0.0"><modules><module>modules/mxc</module></modules></project>')
        self.write("modules/mxc/pom.xml", '<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>io.github.izuloom.korda</groupId><artifactId>mxc</artifactId><version>0-SNAPSHOT</version></project>')
        self.write("products.json", '{"mxc":{"packages":["mxc"]}}')
        self.write("modules/mxc/src/main/java/module-info.java", "module io.github.izuloom.korda.mxc {}")
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java", "package io.github.izuloom.korda.mxc;")
        self.write("eng/build/check.py", "# Controlled fixture driver; never product acceptance.\n")
        self.write("eng/ci/registry.py", (CI / "registry.py").read_text())
        self.base = self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], text=True).strip()

    def write(self, name, content):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def selected(self, base=None, head="HEAD", **kwargs):
        return plan.plan_checks(base or self.base, head, **kwargs)

    def test_foundation_transition_selects_real_bootstrap_and_records_future_consumers(self):
        self.write("modules/mxc/pom.xml", (self.root / "modules/mxc/pom.xml").read_text().replace("</project>", "<description>SDK</description></project>"))
        result = self.selected(head=self.commit(), event="pull_request")
        self.assertEqual(["mxc-ci", "mxc-foundation"], [x["check"] for x in result["lanes"]])
        for check in ("mxc-consumers", "mxc-jvm-tests", "mxc-aot", "mxc-packaging"):
            self.assertIn(check, result["affected_checks"])
            self.assertIn("not_run", result["deferred"][check])
        self.assertEqual(["actions", "java-kotlin", "python"], result["codeql_languages"])
        self.assertFalse(any("Build " in name or "Rehearse " in name for name in result["job_plan"]["required"]))

    def test_removing_hello_smoke_does_not_disable_jvm_or_aot_selection(self):
        self.write("products.json", '{"mxc":{"packages":["mxc"],"smoke":{"mxc":"Hello, World!"}}}')
        base = self.commit()
        self.write("products.json", '{"mxc":{"packages":["mxc"]}}')
        result = self.selected(base, self.commit())
        self.assertEqual({}, result["smoke"])
        self.assertTrue({"mxc-consumers", "mxc-jvm-tests", "mxc-aot"} <= set(result["affected_checks"]))

    def test_new_sdk_source_forces_missing_consumers_blocked(self):
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/Mxc.java", "package io.github.izuloom.korda.mxc; public class Mxc {}")
        result = self.selected(head=self.commit())
        self.assertEqual({}, result["deferred"])
        self.assertIn("java-kotlin", result["codeql_languages"])
        scheduled = {lane["check"] for lane in result["lanes"]}
        self.assertTrue({"mxc-consumers", "mxc-jvm-tests", "mxc-aot"} <= scheduled)
        for name in ("mxc-consumers", "mxc-jvm-tests", "mxc-aot"):
            with contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(2, checks.execute(name, self.root))
            self.assertIn("BLOCKED", output.getvalue())
            self.assertIn("Required task-owned driver", output.getvalue())

    def test_deleted_integrated_driver_cannot_return_to_bootstrap(self):
        self.write("tests/native-image/check.py", "raise SystemExit(0)\n")
        base = self.commit()
        (self.root / "tests/native-image/check.py").unlink()
        result = self.selected(base, self.commit())
        self.assertEqual({}, result["deferred"])
        self.assertIn("mxc-aot", {lane["check"] for lane in result["lanes"]})

    def test_plain_markdown_selects_no_product_checks(self):
        self.write("README.md", "Ordinary project prose.\n")
        result = self.selected(head=self.commit())
        self.assertEqual([], result["lanes"])
        self.assertEqual([], result["affected_checks"])
        self.assertEqual([], result["codeql_languages"])

    def test_overlapping_abi_paths_deduplicate_all_consumers(self):
        self.write("eng/generate/abi/generate.py", "# generator")
        self.write("tests/abi/check.py", "# driver")
        result = self.selected(head=self.commit())
        names = [lane["check"] for lane in result["lanes"]]
        self.assertEqual(len(names), len(set(names)))
        self.assertTrue({"mxc-abi-generator", "mxc-native-build", "mxc-loader", "mxc-ownership", "mxc-jvm-tests", "mxc-aot", "mxc-packaging"} <= set(names))

    def test_dev_only_source_does_not_select_unrelated_native_build(self):
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/dev/Dev.java", "package io.github.izuloom.korda.mxc.dev; class Dev {}")
        result = self.selected(head=self.commit())
        self.assertIn("mxc-aot", result["affected_checks"])
        self.assertNotIn("mxc-native-build", result["affected_checks"])

    def test_multi_commit_push_includes_earlier_source_change(self):
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/loading/Load.java", "class Load {}")
        middle = self.commit()
        self.write("README.md", "Latest commit only changes prose")
        head = self.commit()
        self.assertEqual([], self.selected(middle, head)["affected_checks"])
        self.assertIn("mxc-loader", self.selected(self.base, head)["affected_checks"])

    def test_divergent_pull_request_uses_merge_base_and_actual_head(self):
        self.git("switch", "-q", "-c", "feature")
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/dev/Dev.java", "class Dev {}")
        head = self.commit()
        self.git("switch", "-q", "mxc")
        self.write("eng/native/new-tool.py", "# target-only change")
        target = self.commit()
        result = self.selected(target, head, event="pull_request", target="mxc")
        self.assertEqual(self.base, result["base"])
        self.assertEqual(head, result["head"])
        self.assertIn("mxc-dev", result["affected_checks"])
        self.assertNotIn("mxc-native-build", result["affected_checks"])
        with self.assertRaisesRegex(ValueError, "event head"):
            self.selected(target, head, event="pull_request", checkout="HEAD")
        with self.assertRaisesRegex(ValueError, "target mxc"):
            self.selected(target, head, event="pull_request", target="main")

    def test_rename_and_removed_rule_preserve_surviving_consumers(self):
        old = "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/internal/loading/Move.java"
        new = "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/dev/Move.java"
        self.write(old, "class Move {}")
        base = self.commit()
        (self.root / new).parent.mkdir(parents=True, exist_ok=True)
        (self.root / old).rename(self.root / new)
        result = self.selected(base, self.commit())
        self.assertTrue({"mxc-loader", "mxc-dev", "mxc-aot"} <= set(result["affected_checks"]))
        text = (self.root / "eng/ci/registry.py").read_text()
        text = text.replace("'mxc-loader',", "'mxc-schema',")
        self.write("eng/ci/registry.py", text)
        result = self.selected(base, self.commit())
        self.assertIn("mxc-loader", result["affected_checks"])
        self.assertIn("mxc-jvm-tests", result["affected_checks"])

    def test_first_push_and_missing_shallow_base(self):
        with self.assertRaisesRegex(ValueError, "requires fetched origin/mxc"):
            plan.plan_checks("0" * 40, self.base, event="push")
        self.git("update-ref", "refs/remotes/origin/mxc", self.base)
        first = plan.plan_checks("0" * 40, self.base, event="push")
        self.assertIsNone(first["base"])
        self.assertEqual(set(registry.CHECKS), set(first["affected_checks"]))
        self.write("README.md", "second commit")
        self.commit()
        with tempfile.TemporaryDirectory() as directory:
            clone = Path(directory) / "shallow"
            subprocess.run(["git", "clone", "--quiet", "--depth=1", self.root.as_uri(), str(clone)], check=True)
            os.chdir(clone)
            try:
                with self.assertRaisesRegex(ValueError, "fetch complete history"):
                    plan.plan_checks(self.base, "HEAD", event="push")
            finally:
                os.chdir(self.root)

    def test_explicit_gate_execution_and_host_failures_are_not_passes(self):
        with patch("checks.platform.system", return_value="Windows"), contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(2, checks.execute("mxc-foundation", self.root))
        self.assertIn("Linux", error.getvalue())
        with patch("checks.subprocess.run", return_value=subprocess.CompletedProcess([], 1)), contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(1, checks.execute("mxc-foundation", self.root))
        self.assertIn("FAILED", error.getvalue())
        with patch.object(sys, "argv", ["run.py", "--check", "mxc-aot", "--check", "mxc-aot"]), patch("run.execute", return_value=2) as driver:
            self.assertEqual(2, run.main())
        driver.assert_called_once_with("mxc-aot")

    def test_first_push_uses_known_mxc_ancestry_only_for_bootstrap_scope(self):
        self.write(".gitignore", "target/\n")
        self.write("LICENSE", "Baseline license\n")
        known = self.commit()
        self.git("update-ref", "refs/remotes/origin/mxc", known)
        self.write("eng/ci/new-control.py", "# changed CI input")
        head = self.commit()
        result = plan.plan_checks("0" * 40, head, event="push")
        self.assertIsNone(result["base"])
        self.assertEqual(known, result["bootstrap_base"])
        self.assertEqual(set(registry.CHECKS), set(result["affected_checks"]))
        self.assertEqual({"mxc-ci", "mxc-foundation"}, {lane["check"] for lane in result["lanes"]})
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/New.java", "class New {}")
        result = plan.plan_checks("0" * 40, self.commit(), event="push")
        self.assertEqual({}, result["deferred"])
        self.assertIn("mxc-aot", {lane["check"] for lane in result["lanes"]})

    def test_empty_selftest_suite_and_explicit_all_fail_closed(self):
        (self.root / "eng/ci/tests").mkdir()
        self.write("eng/ci/tests/test_empty.py", "# No tests.\n")
        with contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(2, checks.execute("mxc-ci", self.root))
        self.assertIn("suite is empty", error.getvalue())
        with patch.object(sys, "argv", ["run.py", "--all"]), patch("run.execute", return_value=2) as driver:
            self.assertEqual(2, run.main())
        self.assertEqual(set(registry.CHECKS), {call.args[0] for call in driver.call_args_list})

    def test_manual_event_execution_requires_the_planned_checkout(self):
        self.write("eng/build/check.py", "# changed controlled fixture\n")
        old_head = self.commit()
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/dev/New.java", "class New {}")
        self.commit()
        arguments = ["run.py", "--event", "push", "--base", self.base, "--head", old_head]
        with patch.object(sys, "argv", arguments), patch("run.PRODUCT_ROOT", self.root), \
                patch("run.execute", return_value=0) as driver, contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(1, run.main())
        driver.assert_not_called()
        self.assertIn("checked-out commit differs from the event head", error.getvalue())
        with patch.object(sys, "argv", arguments + ["--list"]), patch("run.execute") as driver, \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(0, run.main())
        driver.assert_not_called()
        self.assertEqual(old_head, json.loads(output.getvalue())["head"])

    def test_manual_event_cannot_execute_drivers_from_another_repository(self):
        self.write("eng/build/check.py", "# changed controlled fixture\n")
        head = self.commit()
        arguments = ["run.py", "--event", "push", "--base", self.base, "--head", head]
        # The fixture checkout matches its planned head, but the real runner
        # belongs to a different product checkout and must not execute there.
        with patch.object(sys, "argv", arguments), patch("run.execute") as driver, \
                contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(1, run.main())
        driver.assert_not_called()
        self.assertIn("product checkout containing this CI runner", error.getvalue())
        with patch.object(sys, "argv", arguments + ["--list"]), patch("run.execute") as driver, \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(0, run.main())
        driver.assert_not_called()
        self.assertEqual(head, json.loads(output.getvalue())["head"])

    def test_descriptors_and_package_annotations_select_real_java_analysis(self):
        for path in ("modules/mxc/src/main/java/module-info.java",
                     "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java"):
            self.assertIn("java-kotlin", registry.languages_for({path}, {"mxc-foundation"}))
        self.assertNotIn("java-kotlin", registry.languages_for({"eng/ci/run.py"}, {"mxc-ci"}))
        self.assertEqual([], registry.languages_for({"module-info.java"}, set()))
