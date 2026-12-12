"""Real-Git regression cases for staged source/dependency routing and event bounds."""

import contextlib
import copy
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

CI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CI))
import checks
import plan
import registry
import run
import verification


class RoutingTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch("run.platform.system", return_value="Linux"))
        self.enterContext(patch("run.platform.machine", return_value="x86_64"))
        self.enterContext(patch.dict(os.environ, RUNNER_ENVIRONMENT="self-hosted"))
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
        for path in registry.BOOTSTRAP_JAVA_SHA256:
            fixture = CI / "tests/data/bootstrap-metadata" / (Path(path).name + ".txt")
            self.write(path, fixture.read_text())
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

    def test_sparse_verification_uses_committed_whitespace_rules(self):
        licenses = "modules/mxc/src/main/resources/META-INF/licenses"
        self.write(licenses + "/.gitattributes", "* -text whitespace=cr-at-eol,-blank-at-eof\n")
        self.write(licenses + "/NOTICE", "License text\r\n\r\n")
        good = self.commit()
        expected = self.selected(head=good)
        self.write("eng/ci/example.py", "value = 1 \n")
        bad = self.commit()

        self.git("sparse-checkout", "set", "--cone", "eng/ci", "scripts/ci")
        self.assertFalse((self.root / licenses / ".gitattributes").exists())
        self.assertEqual(expected, self.selected(head=good))
        with self.assertRaises(subprocess.CalledProcessError) as failure:
            self.selected(base=good, head=bad)
        self.assertEqual(2, failure.exception.returncode)
        self.assertIn(b"eng/ci/example.py:1:", failure.exception.output)

    def test_shared_candidate_identity_routes_its_consumers_in_one_package(self):
        inputs = {"mxc-loader", "mxc-schema", "mxc-api", "mxc-ownership", "mxc-consumers", "mxc-packaging"}
        base = self.existing_components(*sorted(inputs))
        self.write("eng/package/candidate_identity.py", "# Changed artifact identity validation.\n")
        result = self.selected(base, self.commit())
        affected = set(result["affected_checks"])
        self.assertTrue(inputs <= affected)
        self.assertTrue({"mxc-aot", "mxc-jvm-tests", "mxc-consumer-docs"} <= affected)
        self.assertTrue(affected.isdisjoint({"mxc-foundation", "mxc-native-build", "mxc-abi-generator"}))
        self.assertEqual({"mxc"}, {job["product"] for job in result["product_jobs"]})

    def existing_components(self, *names):
        # Source-presence fixtures exercise scheduling only, never acceptance.
        for name in names:
            self.write(registry.CHECKS[name]["driver"], "# Controlled scheduling input, not product evidence.\n")
        return self.commit()

    def test_foundation_transition_selects_real_bootstrap_and_records_future_consumers(self):
        self.write("modules/mxc/pom.xml", (self.root / "modules/mxc/pom.xml").read_text().replace("</project>", "<description>SDK</description></project>"))
        result = self.selected(head=self.commit(), event="pull_request")
        self.assertEqual(["mxc-ci", "mxc-foundation"], [x["check"] for x in result["lanes"] if x["machine"] == "linux"])
        for check in ("mxc-consumers", "mxc-jvm-tests", "mxc-aot", "mxc-packaging"):
            self.assertIn(check, result["affected_checks"])
            self.assertIn("not_run", result["deferred"][check])
        self.assertEqual(["actions", "python"], result["codeql_languages"])
        self.assertEqual([registry.RETIRED_JAVA_CONFIGURATION], result["codeql_retirements"])
        self.assertFalse(any("Build " in name or "Rehearse " in name for name in result["job_plan"]["required"]))

    def test_removing_hello_smoke_does_not_disable_jvm_or_aot_selection(self):
        self.write("products.json", '{"mxc":{"packages":["mxc"],"smoke":{"mxc":"Hello, World!"}}}')
        base = self.commit()
        self.write("products.json", '{"mxc":{"packages":["mxc"]}}')
        result = self.selected(base, self.commit())
        self.assertEqual({}, result["smoke"])
        self.assertTrue({"mxc-consumers", "mxc-jvm-tests", "mxc-aot"} <= set(result["affected_checks"]))

    def test_new_sdk_source_forces_missing_consumers_blocked(self):
        self.write("tests/consumer/java/Probe.java", "class Probe {}")
        self.write("tests/jvm/Probe.java", "class Probe {}")
        self.write("tests/native-image/Probe.java", "class Probe {}")
        base = self.commit()
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/Mxc.java", "package io.github.izuloom.korda.mxc; public class Mxc {}")
        result = self.selected(base, self.commit())
        self.assertIn("java-kotlin", result["codeql_languages"])
        self.assertEqual([], result["codeql_retirements"])
        scheduled = {lane["check"] for lane in result["lanes"]}
        self.assertTrue({"mxc-consumers", "mxc-jvm-tests", "mxc-aot"} <= scheduled)
        for name in ("mxc-consumers", "mxc-jvm-tests", "mxc-aot"):
            self.assertNotIn(name, result["deferred"])
            with contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(2, checks.execute(name, self.root))
            self.assertIn("BLOCKED", output.getvalue())
            self.assertIn("Required task-owned driver", output.getvalue())

    def test_deleted_integrated_driver_cannot_return_to_bootstrap(self):
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/Mxc.java", "package io.github.izuloom.korda.mxc; public class Mxc {}")
        self.write("tests/native-image/check.py", "raise SystemExit(0)\n")
        base = self.commit()
        (self.root / "tests/native-image/check.py").unlink()
        result = self.selected(base, self.commit())
        self.assertNotIn("mxc-aot", result["deferred"])
        self.assertIn("java-kotlin", result["codeql_languages"])
        self.assertEqual([], result["codeql_retirements"])
        self.assertIn("mxc-aot", {lane["check"] for lane in result["lanes"]})

    def test_plain_markdown_selects_no_product_checks(self):
        self.write("README.md", "Ordinary project prose.\n")
        result = self.selected(head=self.commit())
        self.assertEqual([], result["lanes"])
        self.assertEqual([], result["affected_checks"])
        self.assertEqual([], result["codeql_languages"])
        self.assertEqual([], result["codeql_retirements"])
        self.assertFalse(result["release_rehearsal"])

    def test_isolated_release_controls_select_rehearsal_without_unrelated_product_work(self):
        base = self.existing_components("mxc-release-acceptance", "mxc-packaging", "mxc-performance")
        self.write("eng/release/new.py", "# Release assembly logic")
        self.write(".github/actions/mxc-release/action.yml", "name: Release toolchain")
        head = self.commit()
        for event, target, expected in (("pull_request", "mxc", True), ("merge_group", "main", True),
                                         ("push", "mxc", True), ("push", "main", True),
                                         ("push", "task/rehearsal", False)):
            with self.subTest(event=event, target=target):
                result = self.selected(base, head, event=event, target=target)
                self.assertEqual(expected, result["release_rehearsal"])
                self.assertEqual({"mxc-ci"}, {lane["check"] for lane in result["lanes"]})
                self.assertIn("mxc-release-acceptance", result["deferred"])
                self.assertNotIn("mxc-performance", result["affected_checks"])
        self.write("docs/releases/README.md", "Release documentation")
        self.assertFalse(self.selected(head, self.commit(), event="pull_request")["release_rehearsal"])

    def test_promotion_from_actual_pre_migration_tree_and_merge_queue(self):
        (self.root / "eng/ci/registry.py").unlink()
        (self.root / "eng/build/check.py").unlink()
        previous_main = self.commit()
        self.git("update-ref", "refs/remotes/origin/main", previous_main)
        self.write("eng/ci/registry.py", (CI / "registry.py").read_text())
        head = self.existing_components(*(name for name, spec in registry.CHECKS.items() if spec["driver"]))
        expected = set(registry.CHECKS) - registry.POST_INTEGRATION_CHECKS
        for event in ("pull_request", "merge_group", "push"):
            with self.subTest(event=event):
                result = self.selected(previous_main, head, event=event, target="main")
                self.assertEqual("main", result["target"])
                self.assertEqual(previous_main, result["base"])
                self.assertEqual(expected, {lane["check"] for lane in result["lanes"]})
                self.assertTrue(result["release_rehearsal"])
        self.assertEqual(previous_main, plan.plan_checks("0" * 40, head, target="main")["bootstrap_base"])

    def test_main_event_bounds_keep_the_actual_target_for_dispatch_and_merge_queue(self):
        event = self.root / "event.json"
        event.write_text(json.dumps({"merge_group": {"base_sha": self.base, "head_sha": "b" * 40,
                                                     "base_ref": "refs/heads/main"}}))
        with patch.dict(os.environ, GITHUB_EVENT_NAME="merge_group", GITHUB_EVENT_PATH=str(event)):
            self.assertEqual(("merge_group", self.base, "b" * 40, "main"), run.github_bounds())
        for kind in ("schedule", "workflow_dispatch"):
            with patch.dict(os.environ, GITHUB_EVENT_NAME=kind, GITHUB_EVENT_PATH=str(event),
                            GITHUB_REF="refs/heads/main", GITHUB_SHA=self.base):
                self.assertEqual((kind, None, self.base, "main"), run.github_bounds())

    def test_changed_release_assembly_cannot_narrow_an_actual_native_change(self):
        base = self.existing_components("mxc-packaging", "mxc-performance")
        self.write("eng/release/new.py", "# Release assembly logic")
        self.write("eng/native/build.py", "# A real runtime input also changed")
        result = self.selected(base, self.commit(), event="pull_request")
        self.assertTrue(result["release_rehearsal"])
        self.assertIn("mxc-native-build", result["affected_checks"])
        self.assertIn("mxc-performance", result["affected_checks"])

    def test_overlapping_abi_paths_deduplicate_all_consumers(self):
        base = self.existing_components("mxc-loader", "mxc-ownership", "mxc-jvm-tests", "mxc-aot", "mxc-packaging")
        self.write("eng/generate/abi/generate.py", "# generator")
        self.write("tests/abi/check.py", "# driver")
        result = self.selected(base, self.commit())
        names = [lane["check"] for lane in result["lanes"]]
        identities = [(lane["check"], lane["machine"]) for lane in result["lanes"]]
        self.assertEqual(len(identities), len(set(identities)))
        self.assertTrue({"mxc-abi-generator", "mxc-native-build", "mxc-loader", "mxc-ownership", "mxc-jvm-tests", "mxc-aot", "mxc-packaging"} <= set(names))

    def test_real_sdk_change_requires_one_linux_host_and_one_jar_assembly(self):
        base = self.existing_components("mxc-loader", "mxc-jvm-tests", "mxc-aot", "mxc-packaging")
        self.write("upstream/source.lock", "Fixed native input\n")
        result = self.selected(base, self.commit())
        for name in ("mxc-native-build", "mxc-loader", "mxc-jvm-tests", "mxc-aot"):
            lanes = [lane for lane in result["lanes"] if lane["check"] == name and lane["machine"] == "linux"]
            self.assertEqual({"linux"}, {lane["machine"] for lane in lanes})
            self.assertEqual({"ubuntu-26.04"}, {lane["runner"] for lane in lanes})
            if name in {"mxc-jvm-tests", "mxc-aot"}:
                self.assertTrue(all(lane["same_main_jar"] for lane in lanes))
            else:
                self.assertTrue(all(lane["backends"] == [] for lane in lanes))
        self.assertEqual({"linux", "macos-aarch64", "windows-x86_64"}, {lane["machine"] for lane in result["lanes"]
                                                                        if lane["check"] == "mxc-packaging"})
        self.assertIn("same inspected main-JAR SHA-256", result["artifact_cohort_requirement"])

    def test_matrix_orders_native_output_and_parallel_candidate_consumers(self):
        base = self.existing_components("mxc-native-build", "mxc-abi-generator", "mxc-packaging",
                                        "mxc-api", "mxc-consumers", "mxc-schema")
        self.write("tests/schema/input.py", "# Changed schema fixture")
        self.write("eng/native/pins.json", json.dumps({"targets": {"linux-x86_64": "x86_64-unknown-linux-gnu"}}))
        self.write("eng/package/build.py", """
from pathlib import Path
assert Path("native-ready").is_file()
out = Path("modules/mxc/target")
out.mkdir(parents=True)
for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
    (out / ("mxc-0-SNAPSHOT" + suffix)).write_bytes(b"one immutable candidate")
""")
        head = self.commit()
        result = self.selected(base, head, event="pull_request")
        jobs = {j["id"]: j for j in result["product_jobs"]}
        for machine in ("linux", "macos-aarch64"):
            self.assertEqual(["mxc-schema"], jobs["mxc-schema-" + machine]["checks"])
            self.assertEqual({"mxc-native-build", "mxc-abi-generator", "mxc-api", "mxc-consumers", "mxc-packaging"},
                             set(jobs["mxc-candidate-" + machine]["checks"]))
        rendezvous = threading.Barrier(2)
        digests = set()

        def driver(name, *, machine, **options):
            self.assertEqual("linux", machine)
            if name == "mxc-native-build":
                Path("native-ready").touch()
                return 0
            self.assertTrue(Path("native-ready").is_file())
            if name == "mxc-abi-generator":
                self.assertEqual(("x86_64-unknown-linux-gnu", "release", "libmxc_ffi.so"),
                                 Path(os.environ["MXC_NATIVE_LIBRARY"]).parts[-3:])
            else:
                jar = Path(os.environ["MXC_CANDIDATE_JAR"])
                self.assertEqual(b"one immutable candidate", jar.read_bytes())
                digests.add(os.environ["MXC_CANDIDATE_SHA256"])
                if name in {"mxc-api", "mxc-consumers"}:
                    rendezvous.wait(timeout=5)
            return 0

        command = ["run.py", "--event", "pull_request", "--base", base, "--head", head]
        with patch.dict(os.environ), patch("run.PRODUCT_ROOT", self.root), patch("run.platform.machine", return_value="x86_64"), \
                patch("run.execute", side_effect=driver) as run_driver, contextlib.redirect_stdout(io.StringIO()), \
                patch.object(sys, "argv", [*command, "--job", "mxc-candidate-linux"]):
            self.assertEqual(0, run.main())
        self.assertEqual(5, run_driver.call_count)
        self.assertEqual(1, len(digests))
        for failure in (1, 2):
            with patch("run.PRODUCT_ROOT", self.root), patch("run.platform.machine", return_value="x86_64"), \
                    patch("run.execute", return_value=failure) as producer, contextlib.redirect_stdout(io.StringIO()), \
                    patch.object(sys, "argv", [*command, "--job", "mxc-candidate-linux"]):
                self.assertEqual(failure, run.main())
                self.assertEqual(["mxc-native-build"], [call.args[0] for call in producer.call_args_list])
        with patch("run.PRODUCT_ROOT", self.root), patch("run.execute") as execute, \
                patch.object(sys, "argv", [*command, "--job", "mxc-candidate-macos-aarch64"]), \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(1, run.main())
            execute.assert_not_called()

    def test_windows_matrix_produces_and_reuses_one_candidate_on_its_native_host(self):
        base = self.existing_components("mxc-native-build", "mxc-abi-generator", "mxc-loader",
                                        "mxc-schema", "mxc-api", "mxc-consumers", "mxc-packaging")
        self.write("eng/build/check.py", "# Controlled routing fixture")
        head = self.commit()
        result = self.selected(base, head, event="pull_request")
        windows_jobs = [job for job in result["product_jobs"] if job["machine"] == "windows-x86_64"]
        self.assertEqual({"mxc-foundation-windows-x86_64", "mxc-schema-windows-x86_64", "mxc-candidate-windows-x86_64"},
                         {job["id"] for job in windows_jobs})
        self.assertTrue(all(job["runner"] == "windows-2025" for job in windows_jobs))
        candidate_job = next(job for job in windows_jobs if job["id"] == "mxc-candidate-windows-x86_64")
        self.assertTrue(candidate_job["graalvm"])
        self.assertEqual({"mxc-native-build", "mxc-abi-generator", "mxc-loader", "mxc-api", "mxc-consumers", "mxc-packaging"},
                         set(candidate_job["checks"]))
        self.assertNotIn("linux-aarch64", result["machine_requirements"])
        self.write("eng/native/pins.json", json.dumps({"targets": {"windows-x86_64": "x86_64-pc-windows-msvc"}}))
        self.write("eng/package/build.py", """
from pathlib import Path
import sys
assert sys.argv[1:] == ["--runtime-set", "windows"]
assert Path("native-ready").is_file()
out = Path("modules/mxc/target")
out.mkdir(parents=True)
for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
    (out / ("mxc-0-SNAPSHOT" + suffix)).write_bytes(b"windows candidate")
""")
        head = self.commit()
        digests = set()

        def driver(name, *, machine, separate_consumers):
            self.assertEqual("windows-x86_64", machine)
            self.assertTrue(separate_consumers)
            if name == "mxc-native-build":
                Path("native-ready").touch()
            elif name == "mxc-abi-generator":
                self.assertEqual(("x86_64-pc-windows-msvc", "release", "mxc_ffi.dll"),
                                 Path(os.environ["MXC_NATIVE_LIBRARY"]).parts[-3:])
            else:
                jar = Path(os.environ["MXC_CANDIDATE_JAR"])
                self.assertEqual(b"windows candidate", jar.read_bytes())
                digests.add(os.environ["MXC_CANDIDATE_SHA256"])
            return 0

        command = ["run.py", "--event", "pull_request", "--base", base, "--head", head,
                   "--job", "mxc-candidate-windows-x86_64", "--prepare"]
        with patch.dict(os.environ), patch("run.PRODUCT_ROOT", self.root), \
                patch("run.platform.system", return_value="Windows"), patch("run.platform.machine", return_value="AMD64"), \
                patch("prepare.prepare", return_value={}) as prepare, patch("run.execute", side_effect=driver) as execute, \
                contextlib.redirect_stdout(io.StringIO()), patch.object(sys, "argv", command):
            self.assertEqual(0, run.main())
        prepare.assert_called_once_with(check="mxc-abi-generator", install_system=False)
        self.assertEqual(1, len(digests))
        self.assertEqual(set(candidate_job["checks"]), {call.args[0] for call in execute.call_args_list})

    def test_schema_propagates_to_real_jvm_aot_and_packages(self):
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/config/Config.java", "class Config {}")
        result = self.selected(head=self.commit())
        self.assertTrue({"mxc-api", "mxc-policy", "mxc-dev", "mxc-jvm-tests", "mxc-aot", "mxc-packaging"} <= set(result["affected_checks"]))
        self.assertNotIn("mxc-native-build", result["affected_checks"])

    def test_event_dispatch_runs_each_check_once_and_its_blocked_result(self):
        base = self.existing_components("mxc-aot")
        self.write("upstream/source.lock", "Fixed native input\n")
        head = self.commit()
        arguments = ["run.py", "--event", "push", "--base", base, "--head", head]
        with patch.object(sys, "argv", arguments), patch("run.PRODUCT_ROOT", self.root), \
                patch("run.execute", side_effect=lambda name, *, machine: 2 if name == "mxc-aot" else 0) as driver, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(2, run.main())
        identities = [(call.args[0], call.kwargs["machine"]) for call in driver.call_args_list]
        self.assertEqual(len(identities), len(set(identities)))
        self.assertIn(("mxc-aot", "linux"), identities)

    def test_package_job_consumes_one_candidate_across_drivers(self):
        base = self.existing_components("mxc-packaging", "mxc-api")
        self.write("tests/api/candidate-input.txt", "Changed API consumer fixture")
        self.write("eng/package/build.py", """from pathlib import Path
out = Path("modules/mxc/target")
out.mkdir(parents=True, exist_ok=True)
with Path("build-count").open("a") as log:
    log.write("built\\n")
for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
    (out / ("mxc-0-SNAPSHOT" + suffix)).write_bytes(b"controlled fixture")
""")
        head = self.commit()
        event = self.root / "event.json"
        event.write_text(json.dumps({"pull_request": {"base": {"sha": base, "ref": "mxc"}, "head": {"sha": head}}}))
        environment = {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": str(event)}
        arguments = ["run.py", "--github-event", "--product", "mxc"]
        paths = set()

        def check_candidate(name, *, machine, current_linux):
            self.assertTrue(current_linux)
            jar = Path(os.environ["MXC_CANDIDATE_JAR"])
            paths.add(jar)
            self.assertEqual(b"controlled fixture", jar.read_bytes())
            self.assertEqual("0-SNAPSHOT", os.environ["MXC_CANDIDATE_VERSION"])
            with jar.open("rb") as source:
                self.assertEqual(hashlib.file_digest(source, "sha256").hexdigest(), os.environ["MXC_CANDIDATE_SHA256"])
            self.assertEqual((self.root / "modules/mxc/pom.xml").read_bytes(),
                             Path(os.environ["MXC_CANDIDATE_POM"]).read_bytes())
            return 0

        with patch.dict(os.environ, environment), patch.object(sys, "argv", arguments), \
                patch("run.PRODUCT_ROOT", self.root), patch("run.execute", side_effect=check_candidate) as driver, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, run.main())
        self.assertGreater(driver.call_count, 1)
        self.assertEqual(["built"], (self.root / "build-count").read_text().splitlines())
        self.assertEqual(1, len(paths))
        self.assertFalse(paths.pop().exists())

        def changed_candidate(name, *, machine, current_linux):
            Path(os.environ["MXC_CANDIDATE_JAR"]).write_bytes(b"unexpected change")
            return 0

        with patch.dict(os.environ, environment), patch.object(sys, "argv", arguments), \
                patch("run.PRODUCT_ROOT", self.root), patch("run.execute", side_effect=changed_candidate) as driver, \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as report:
            self.assertEqual(1, run.main())
        self.assertEqual(1, driver.call_count)
        self.assertIn("the frozen MXC product files changed", report.getvalue())
        self.assertIn("BLOCKED mxc-packaging", report.getvalue())

    def test_failed_assembly_run_keeps_independent_checks_and_rejects_stale_inputs(self):
        self.write("eng/native/pins.json", json.dumps({"targets": {"linux-x86_64": "x86_64-unknown-linux-gnu"}}))
        base = self.existing_components("mxc-packaging", "mxc-api", "mxc-abi-generator")
        self.write("eng/generate/abi/bindings.txt", "Changed real Git input")
        self.write("eng/package/build.py", """from pathlib import Path
import os
assert 'MXC_CANDIDATE_JAR' not in os.environ
with Path("attempts").open("a") as log:
    log.write("attempt\\n")
raise SystemExit(int(os.environ['ASSEMBLY_EXIT']))
""")
        head = self.commit()
        event = self.root / "event.json"
        event.write_text(json.dumps({"pull_request": {"base": {"sha": base, "ref": "mxc"}, "head": {"sha": head}}}))
        environment = {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": str(event),
                       "MXC_CANDIDATE_JAR": "/stale/outside/this/checkout.jar"}
        arguments = ["run.py", "--github-event", "--product", "mxc"]
        for code in (1, 2):
            with patch.dict(os.environ, {**environment, "ASSEMBLY_EXIT": str(code)}), patch.object(sys, "argv", arguments), \
                    patch("run.PRODUCT_ROOT", self.root), patch("run.execute", return_value=0) as driver, \
                    contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as report:
                self.assertEqual(code, run.main())
            calls = {call.args[0] for call in driver.call_args_list}
            self.assertIn("mxc-abi-generator", calls)
            self.assertNotIn("mxc-packaging", calls)
            self.assertIn("BLOCKED mxc-packaging", report.getvalue())
        self.assertEqual(["attempt", "attempt"], (self.root / "attempts").read_text().splitlines())

    def test_compatibility_only_job_provisions_its_nested_aot_backends(self):
        base = self.existing_components("mxc-compatibility")
        self.write("tests/compatibility/input.py", "# Changed compatibility input")
        head = self.commit()
        event = self.root / "event.json"
        event.write_text(json.dumps({"pull_request": {"base": {"sha": base, "ref": "mxc"}, "head": {"sha": head}}}))
        arguments = ["run.py", "--github-event", "--product", "mxc", "--prepare", "--install-system"]
        environment = {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": str(event)}
        fixture = contextlib.nullcontext(({}, "No existing subordinate IDs"))
        with patch.dict(os.environ, environment), patch.object(sys, "argv", arguments), \
                patch("run.PRODUCT_ROOT", self.root), patch("run.execute", return_value=2) as driver, \
                patch("prepare.prepare", return_value={}), patch("prepare.hosted_lxc_profile", return_value=fixture) as setup, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(2, run.main())
        setup.assert_called_once_with()
        driver.assert_called_once_with("mxc-compatibility", machine="linux", current_linux=True,
                                       unprivileged_lxc_blocker="No existing subordinate IDs")
        event.write_text(json.dumps({"pull_request": {"base": {"sha": base, "ref": "main"}, "head": {"sha": head}}}))
        with patch.dict(os.environ, {**environment, "RUNNER_ENVIRONMENT": "github-hosted"}), \
                patch.object(sys, "argv", arguments), patch("run.PRODUCT_ROOT", self.root), \
                patch("run.execute", return_value=0) as driver, patch("prepare.prepare", return_value={}), \
                patch("prepare.hosted_lxc_profile", return_value=contextlib.nullcontext(({}, None))), \
                patch("prepare.hosted_backend_blockers", return_value={"bubblewrap": "observed"}) as observed, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, run.main())
        observed.assert_called_once_with(set(registry.CHECKS["mxc-aot"]["backends"]), None)
        driver.assert_called_once_with("mxc-compatibility", machine="linux", current_linux=True,
                                       hosted_blockers={"bubblewrap": "observed"})

    def test_package_job_prepares_once_and_returns_each_selected_driver_outcome(self):
        self.write("eng/native/pins.json", json.dumps({"targets": {"linux-x86_64": "x86_64-unknown-linux-gnu"}}))
        base = self.existing_components("mxc-native-build", "mxc-abi-generator")
        self.write("eng/generate/abi/input.txt", "changed ABI input")
        head = self.commit()
        event = self.root / "event.json"
        event.write_text(json.dumps({"pull_request": {"base": {"sha": base, "ref": "mxc"}, "head": {"sha": head}}}))
        arguments = ["run.py", "--github-event", "--product", "mxc", "--prepare", "--install-system"]
        environment = {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": str(event)}
        for result in (0, 1, 2):
            def execute(name, *, machine, current_linux):
                self.assertTrue(current_linux)
                self.assertEqual("linux", machine)
                self.assertEqual("prepared", os.environ["MXC_TEST_PACKAGE_INPUT"])
                return result if name == "mxc-abi-generator" else 0

            with self.subTest(result=result), patch.dict(os.environ, environment), patch.object(sys, "argv", arguments), \
                    patch("run.PRODUCT_ROOT", self.root), patch("run.execute", side_effect=execute) as driver, \
                    patch("prepare.prepare", return_value={"MXC_TEST_PACKAGE_INPUT": "prepared"}) as provision, \
                    contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(result, run.main())
                self.assertEqual(["mxc-native-build", "mxc-abi-generator"], [call.args[0] for call in driver.call_args_list])
                provision.assert_called_once_with(check="mxc-abi-generator", install_system=True)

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
        with self.assertRaisesRegex(ValueError, "base commit"):
            self.selected(target, head, event="pull_request", target="main")
        with self.assertRaisesRegex(ValueError, "base commit"):
            self.selected(target, head, event="merge_group", target="mxc")
        with self.assertRaisesRegex(ValueError, "target mxc or main"):
            self.selected(target, head, event="pull_request", target="other")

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

    def test_backend_rename_or_removal_validates_each_committed_registry_independently(self):
        for mutation in ("rename", "remove"):
            with self.subTest(mutation=mutation):
                self.git("reset", "--hard", "--quiet", self.base)
                new_checks = copy.deepcopy(registry.CHECKS)
                new_backends = copy.deepcopy(registry.BACKENDS)
                old = new_backends.pop("bubblewrap")
                if mutation == "rename": new_backends["bubblewrap-v2"] = old
                for spec in new_checks.values():
                    spec["backends"] = [("bubblewrap-v2" if name == "bubblewrap" else name)
                                        for name in spec["backends"] if name != "bubblewrap" or mutation == "rename"]
                values = {"CHECKS": new_checks, "PATH_RULES": registry.PATH_RULES,
                          "MACHINES": registry.MACHINES, "BACKENDS": new_backends}
                self.write("eng/ci/registry.py", "\n".join(f"{name} = {value!r}" for name, value in values.items()) + "\n")
                head = self.commit()
                with patch.object(registry, "BACKENDS", new_backends):
                    result = self.selected(head=head)
                self.assertEqual(set(registry.CHECKS) - {"mxc-foundation"}, set(result["affected_checks"]))
                self.assertTrue({"mxc-process", "mxc-jvm-tests", "mxc-aot"} <= set(result["affected_checks"]))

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
            self.assertEqual(2, checks.execute("mxc-foundation", self.root, machine="linux"))
        self.assertIn("Linux", error.getvalue())
        with patch("checks.subprocess.run", return_value=subprocess.CompletedProcess([], 1)), contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(1, checks.execute("mxc-foundation", self.root))
        self.assertIn("FAILED", error.getvalue())
        with patch.object(sys, "argv", ["run.py", "--check", "mxc-aot", "--check", "mxc-aot"]), patch("run.execute", return_value=2) as driver:
            self.assertEqual(2, run.main())
        driver.assert_called_once_with("mxc-aot", machine=None)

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
        self.assertNotIn("mxc-api", result["deferred"])
        self.assertIn("mxc-api", {lane["check"] for lane in result["lanes"]})
        self.assertIn("mxc-aot", result["affected_checks"])
        self.assertIn("future component", result["deferred"]["mxc-aot"])

    def test_upstream_component_runs_on_the_execution_host_without_preaccepting_future_consumers(self):
        self.write("eng/native/build.py", "# Controlled native source fixture.\n")
        self.write("eng/native/check.py", "# Controlled native handler fixture.\n")
        result = self.selected(head=self.commit(), event="pull_request")
        actual = {(lane["check"], lane["machine"]) for lane in result["lanes"]}
        self.assertEqual({("mxc-native-build", "linux"), ("mxc-native-build", "macos-aarch64"),
                          ("mxc-native-build", "windows-x86_64")}, actual)
        self.assertIn("mxc-loader", result["affected_checks"])
        self.assertIn("future component", result["deferred"]["mxc-loader"])
        self.assertIn("formal post-integration", result["deferred"]["mxc-review"])
        self.assertEqual([registry.RETIRED_JAVA_CONFIGURATION], result["codeql_retirements"])

    def test_future_owner_with_source_but_missing_driver_is_required(self):
        self.write("tests/loader/ExistingProbe.java", "class ExistingProbe {}")
        base = self.commit()
        self.write("eng/native/build.py", "# Changed upstream input.\n")
        result = self.selected(base, self.commit())
        self.assertNotIn("mxc-loader", result["deferred"])
        self.assertIn("mxc-loader", {lane["check"] for lane in result["lanes"]})
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, checks.execute("mxc-loader", self.root))

    def test_complete_component_population_keeps_every_functional_lane(self):
        names = [name for name, spec in registry.CHECKS.items() if spec["driver"]]
        base = self.existing_components(*names)
        self.write("eng/ci/changed.py", "# Actual control-plane change.\n")
        result = self.selected(base, self.commit())
        scheduled = {lane["check"] for lane in result["lanes"]}
        self.assertEqual(set(registry.CHECKS) - {"mxc-foundation"} - registry.POST_INTEGRATION_CHECKS, scheduled)
        self.assertEqual(registry.POST_INTEGRATION_CHECKS, set(result["deferred"]))

    def test_post_integration_source_selects_control_regressions_not_self_approval(self):
        self.write("eng/release/check-review.py", "# Controlled formal-review handler fixture.\n")
        self.write("eng/release/check.py", "# Controlled release handler fixture.\n")
        result = self.selected(head=self.commit(), event="pull_request")
        self.assertEqual({"mxc-ci"}, {lane["check"] for lane in result["lanes"]})
        self.assertEqual({"mxc-ci"}, set(result["control_checks"]))
        self.assertEqual(registry.POST_INTEGRATION_CHECKS, set(result["deferred"]))
        with patch.object(sys, "argv", ["run.py", "--check", "mxc-review", "--check", "mxc-release-acceptance"]), \
                patch("run.execute", return_value=2) as driver:
            self.assertEqual(2, run.main())
        self.assertEqual(registry.POST_INTEGRATION_CHECKS, {call.args[0] for call in driver.call_args_list})

    def test_deleted_post_integration_handler_still_blocks_ordinary_integration(self):
        base = self.existing_components("mxc-review")
        (self.root / registry.CHECKS["mxc-review"]["driver"]).unlink()
        result = self.selected(base, self.commit())
        self.assertNotIn("mxc-review", result["deferred"])
        self.assertIn("mxc-review", {lane["check"] for lane in result["lanes"]})
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, checks.execute("mxc-review", self.root))

    def test_unknown_build_inputs_cannot_hide_missing_required_checks(self):
        self.write("unregistered-build-input.py", "# Owner registration is required.\n")
        result = self.selected(head=self.commit())
        self.assertEqual(registry.POST_INTEGRATION_CHECKS, set(result["deferred"]))
        self.assertEqual(set(registry.CHECKS) - registry.POST_INTEGRATION_CHECKS,
                         {lane["check"] for lane in result["lanes"]})

    def test_first_push_uses_old_ownership_when_driver_and_rule_move(self):
        known = self.existing_components("mxc-aot")
        self.git("update-ref", "refs/remotes/origin/mxc", known)
        (self.root / registry.CHECKS["mxc-aot"]["driver"]).unlink()
        changed_checks = copy.deepcopy(registry.CHECKS)
        changed_checks["mxc-aot"]["driver"] = "tests/relocated-aot/check.py"
        changed_rules = [(pattern, ["mxc-api"] if pattern == "tests/native-image/" else owners)
                         for pattern, owners in registry.PATH_RULES]
        values = {"CHECKS": changed_checks, "PATH_RULES": changed_rules,
                  "MACHINES": registry.MACHINES, "BACKENDS": registry.BACKENDS}
        self.write("eng/ci/registry.py", "\n".join(f"{name} = {value!r}" for name, value in values.items()) + "\n")
        result = plan.plan_checks("0" * 40, self.commit(), event="push")
        self.assertNotIn("mxc-aot", result["deferred"])
        self.assertEqual({"linux"},
                         {lane["machine"] for lane in result["lanes"] if lane["check"] == "mxc-aot"})

    def test_final_verifier_rejects_forged_future_or_formal_disposition(self):
        base = self.existing_components("mxc-loader")
        self.write("eng/native/build.py", "# Changed native input.\n")
        head = self.commit()
        declared = self.selected(base, head, event="pull_request")
        self.assertEqual(declared, self.verify_declared_plan(declared, base, head))
        for reason in ("not_run: future component", "not_run: formal post-integration acceptance"):
            forged = copy.deepcopy(declared)
            forged["deferred"]["mxc-loader"] = reason
            forged["lanes"] = [lane for lane in forged["lanes"] if lane["check"] != "mxc-loader"]
            forged["product_jobs"] = registry.product_jobs(forged["lanes"])
            forged["job_plan"] = registry.jobs_for("pull_request", forged["lanes"], forged["codeql_languages"],
                                                  release_rehearsal=forged["release_rehearsal"])
            with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, "independently verified"):
                self.verify_declared_plan(forged, base, head)

    def test_empty_selftest_suite_and_explicit_all_fail_closed(self):
        (self.root / "eng/ci/tests").mkdir()
        self.write("eng/ci/tests/test_empty.py", "# No tests.\n")
        with contextlib.redirect_stderr(io.StringIO()) as error:
            self.assertEqual(2, checks.execute("mxc-ci", self.root))
        self.assertIn("suite is empty", error.getvalue())
        with patch.object(sys, "argv", ["run.py", "--all"]), patch("run.execute", return_value=2) as driver:
            self.assertEqual(2, run.main())
        self.assertEqual(set(registry.CHECKS), {call.args[0] for call in driver.call_args_list})
        identities = {(call.args[0], call.kwargs["machine"]) for call in driver.call_args_list}
        self.assertIn(("mxc-aot", "linux"), identities)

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

    def test_java_retirement_requires_exact_committed_paths_modes_and_bytes(self):
        package = "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java"
        for mutation in ("hidden_class", "unicode_escape", "comment", "executable", "symlink",
                         "move", "delete", "extra_java", "extra_kotlin", "extra_script"):
            with self.subTest(mutation=mutation):
                self.git("reset", "--hard", "--quiet", self.base)
                self.write("eng/ci/changed.py", "# Select real CI checks.\n")
                path = self.root / package
                if mutation in {"hidden_class", "unicode_escape", "comment"}:
                    suffix = {"hidden_class": "\nclass Hidden {}\n", "unicode_escape": r"\u0063lass Hidden {}",
                              "comment": "\n// Metadata changed.\n"}[mutation]
                    path.write_text(path.read_text() + suffix)
                if mutation == "executable": path.chmod(0o755)
                if mutation == "symlink":
                    path.unlink()
                    path.symlink_to("../../../../module-info.java")
                if mutation == "move": path.rename(path.with_name("moved-package-info.java"))
                if mutation == "delete": path.unlink()
                if mutation.startswith("extra_"):
                    extension = {"extra_java": "java", "extra_kotlin": "kt", "extra_script": "kts"}[mutation]
                    self.write("docs/Example." + extension, "class Example {}")
                result = self.selected(head=self.commit())
                self.assertEqual([], result["codeql_retirements"])
                self.assertIn("java-kotlin", result["codeql_languages"])

    def test_java_metadata_proof_ignores_uncommitted_worktree_contents(self):
        self.write("eng/ci/changed.py", "# Select real CI checks.\n")
        head = self.commit()
        package = next(path for path in registry.BOOTSTRAP_JAVA_SHA256 if path.endswith("package-info.java"))
        self.write(package, "package wrong; class Hidden {}")
        result = self.selected(head=head)
        self.assertEqual([registry.RETIRED_JAVA_CONFIGURATION], result["codeql_retirements"])
        self.assertEqual(["actions", "python"], result["codeql_languages"])

    def verify_declared_plan(self, declared, base, head, *, target="mxc"):
        event = self.root / "event.json"
        event.write_text(json.dumps({"pull_request": {"base": {"sha": base, "ref": target}, "head": {"sha": head}}}))
        groups = {name: {"result": result} for name, result in declared["job_plan"]["groups"].items()}
        groups["plan"]["outputs"] = {"plan": json.dumps(declared)}
        with patch.dict(os.environ, {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": str(event)}):
            verification.expected_jobs("pull_request", groups)
            return verification.verify_event_plan(groups)

    def test_verifier_independently_rejects_omitted_rehearsal_on_main(self):
        self.write("eng/release/new.py", "# Release assembly input")
        head = self.commit()
        declared = self.selected(head=head, event="pull_request", target="main")
        self.assertEqual(declared, self.verify_declared_plan(declared, self.base, head, target="main"))
        forged = dict(declared, release_rehearsal=False,
                      job_plan=registry.jobs_for("pull_request", declared["lanes"], declared["codeql_languages"]))
        with self.assertRaisesRegex(ValueError, "independently verified"):
            self.verify_declared_plan(forged, self.base, head, target="main")

    def test_verifier_independently_replans_event_and_rejects_forged_retirement(self):
        self.write("eng/ci/changed.py", "# Select real CI checks.\n")
        head = self.commit()
        declared = self.selected(head=head, event="pull_request")
        self.assertEqual(declared, self.verify_declared_plan(declared, self.base, head))
        for key, value in (("head", self.base), ("base", head), ("codeql_retirements", [])):
            forged = copy.deepcopy(declared)
            forged[key] = value
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "independently verified"):
                self.verify_declared_plan(forged, self.base, head)
        with self.assertRaisesRegex(ValueError, "event head"):
            self.verify_declared_plan(declared, self.base, self.base)
        (self.root / "event.json").unlink()
        self.write("modules/mxc/src/main/java/io/github/izuloom/korda/mxc/Mxc.java", "class Mxc {}")
        head = self.commit()
        forged = self.selected(head=head, event="pull_request")
        self.assertEqual([], forged["codeql_retirements"])
        forged["codeql_retirements"] = [registry.RETIRED_JAVA_CONFIGURATION]
        forged["codeql_languages"] = ["actions", "python"]
        forged["job_plan"] = registry.jobs_for("pull_request", forged["lanes"], forged["codeql_languages"],
                                              release_rehearsal=forged["release_rehearsal"])
        with self.assertRaisesRegex(ValueError, "independently verified"):
            self.verify_declared_plan(forged, self.base, head)

    def test_verifier_uses_event_before_tree_for_deleted_component_guard(self):
        self.write("tests/native-image/check.py", "# Existing real component driver.\n")
        actual_base = self.commit()
        (self.root / "tests/native-image/check.py").unlink()
        self.write("eng/ci/changed.py", "# Changed CI input.\n")
        head = self.commit()
        forged = self.selected(head=head, event="pull_request")
        self.assertEqual([registry.RETIRED_JAVA_CONFIGURATION], forged["codeql_retirements"])
        with self.assertRaisesRegex(ValueError, "independently verified"):
            self.verify_declared_plan(forged, actual_base, head)
