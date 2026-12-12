"""Verify explicit task execution and native backend observations."""

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[3]))
from eng.build import check_task
from eng.build.check_task import CHECKS, MACHINES


class PrerequisiteTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def driver(self, name):
        driver = self.root / CHECKS[name]["driver"]
        driver.parent.mkdir(parents=True, exist_ok=True)
        driver.write_text("# Controlled dispatcher fixture, not a product acceptance driver.\n")

    @contextlib.contextmanager
    def host(self, *, cpu="x86_64", system="Linux", distribution="ubuntu", version="24.04",
             libc=("glibc", "2.39"), openssl="OpenSSL 3.0.13", missing=(), outcome=0):
        executed = []

        def command(arguments, **options):
            if arguments == ["openssl", "version"]:
                return subprocess.CompletedProcess(arguments, 0, stdout=openssl, stderr="")
            executed.append((arguments, options))
            return subprocess.CompletedProcess(arguments, outcome)

        with contextlib.ExitStack() as stack:
            for target, result in (("platform.system", system), ("platform.machine", cpu),
                                   ("platform.freedesktop_os_release", {"ID": distribution, "VERSION_ID": version}),
                                   ("platform.libc_ver", libc)):
                stack.enter_context(patch("eng.build.check_task." + target, return_value=result))
            stack.enter_context(patch("eng.build.check_task.shutil.which", side_effect=lambda name: None if name in missing else "/usr/bin/" + name))
            stack.enter_context(patch("eng.build.check_task.subprocess.run", side_effect=command))
            stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
            yield executed

    def test_wrong_platform_or_binary_family_blocks_before_the_driver(self):
        self.driver("mxc-native-build")
        variants = ({"system": "Windows"}, {"cpu": "aarch64"}, {"libc": ("musl", "1.2.5")},
                    {"openssl": "OpenSSL 1.1.1"}, {"missing": ("openssl",)})
        for values in variants:
            with self.subTest(values=values), self.host(**values) as executed, contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(2, check_task.execute("mxc-native-build", self.root, machine="linux-x86_64"))
            self.assertEqual([], executed)
            self.assertIn("BLOCKED", output.getvalue())

    def test_linux_distribution_and_glibc_version_are_evidence_not_equality_gates(self):
        self.driver("mxc-native-build")
        for distribution, version, libc_version in (("debian", "13", "2.41"),
                                                   ("ubuntu", "22.04", "2.35"),
                                                   ("fedora", "44", "2.43")):
            with self.subTest(distribution=distribution), self.host(
                    distribution=distribution, version=version, libc=("glibc", libc_version)) as executed:
                self.assertEqual(0, check_task.execute("mxc-native-build", self.root, machine="linux-x86_64"))
            self.assertEqual(1, len(executed))
        # The real driver still has to reject an unsatisfied measured binary dependency.
        with self.host(distribution="debian", version="13", libc=("glibc", "2.41"), outcome=1), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(1, check_task.execute("mxc-native-build", self.root, machine="linux-x86_64"))

    def test_matching_cpu_lane_and_context_reach_the_exact_driver(self):
        self.driver("mxc-jvm-tests")
        machine = "linux-x86_64"
        with self.host() as executed, patch.dict(os.environ, {"MXC_CANDIDATE_VERSION": "0.0.123"}):
            self.assertEqual(0, check_task.execute("mxc-jvm-tests", self.root, machine=machine))
        self.assertEqual(1, len(executed))
        command, options = executed[0]
        self.assertEqual([sys.executable, "tests/integration/jvm/check.py"], command)
        self.assertEqual(self.root, options["cwd"])
        environment = options["env"]
        self.assertEqual(machine, environment["MXC_CI_MACHINE"])
        self.assertEqual(MACHINES[machine], json.loads(environment["MXC_CI_MACHINE_REQUIREMENTS"]))
        self.assertEqual(["bubblewrap", "lxc-unprivileged", "lxc-privileged"], json.loads(environment["MXC_CI_BACKEND_PROFILES"]))
        self.assertEqual("true", environment["MXC_CI_SAME_MAIN_JAR_REQUIRED"])
        self.assertEqual("0.0.123", environment["MXC_CANDIDATE_VERSION"])

    def test_current_host_records_identity_deferrals_and_requires_an_actual_driver(self):
        self.driver("mxc-linux-tests")
        for uid, expected in ((1000, ["bubblewrap", "lxc-unprivileged"]), (0, ["bubblewrap", "lxc-privileged"])):
            with self.subTest(uid=uid), self.host() as executed, patch("eng.build.check_task.os.geteuid", return_value=uid, create=True):
                self.assertEqual(0, check_task.execute("mxc-linux-tests", self.root, current_linux=True))
            env = executed[0][1]["env"]
            self.assertEqual(expected, json.loads(env["MXC_CI_BACKEND_PROFILES"]))
            self.assertEqual(set(CHECKS["mxc-linux-tests"]["backends"]) - set(expected),
                             set(json.loads(env["MXC_CI_DEFERRED_PROFILES"])))
        for outcome in (1, 2):
            with self.host(outcome=outcome), patch("eng.build.check_task.os.geteuid", return_value=1000, create=True):
                self.assertEqual(outcome, check_task.execute("mxc-linux-tests", self.root, current_linux=True))

    def test_current_host_without_requested_backend_cannot_pass(self):
        self.driver("mxc-container")
        with self.host(missing=("lxc-start",)), contextlib.redirect_stderr(io.StringIO()) as output:
            self.assertEqual(2, check_task.execute("mxc-container", self.root, current_linux=True))
        self.assertIn("Every requested backend", output.getvalue())

    def test_observer_reports_the_real_child_environment_and_exit(self):
        name = "mxc-linux-tests"
        machine = "linux-x86_64"
        self.driver(name)
        (self.root / CHECKS[name]["driver"]).write_text(
            "import json, os, sys\nfrom pathlib import Path\n"
            "Path('received.json').write_text(json.dumps([os.environ['MXC_CI_VALIDATION_PROFILE'],"
            "json.loads(os.environ['MXC_CI_BACKEND_PROFILES']),json.loads(os.environ['MXC_CI_DEFERRED_PROFILES'])]))\n"
            "sys.exit(int(os.environ['TEST_DRIVER_EXIT']))\n")
        hosted = {"bubblewrap": "namespace permission denied", "lxc-unprivileged": "mapping permission denied"}
        for current, blockers, child_exit in [(False, None, 0), (True, None, 17), (True, hosted, 2)]:
            observed = []
            with (self.subTest(current=current, blockers=blockers), patch("eng.build.check_task.os.geteuid", return_value=1000, create=True),
                  patch("eng.build.check_task.prerequisites", return_value={}), patch.dict(os.environ, TEST_DRIVER_EXIT=str(child_exit))):
                code = check_task.execute(name, self.root, machine=machine, current_linux=current, hosted_blockers=blockers,
                                      observe_driver=observed.append)
            self.assertEqual(1 if child_exit == 17 else child_exit, code)
            profile, selected, deferred = json.loads((self.root / "received.json").read_text())
            self.assertEqual([{"started": True, "driverExit": child_exit, "validationProfile": profile,
                               "selectedBackends": selected, "deferredBackends": deferred,
                               "missingBackendCommands": {}}], observed)
        (self.root / CHECKS[name]["driver"]).unlink()
        observed = []
        self.assertEqual(2, check_task.execute(name, self.root, machine=machine, observe_driver=observed.append))
        self.assertEqual([{"started": False, "reason": "Required task-owned driver is unavailable: " +
                           CHECKS[name]["driver"]}], observed)

    def test_hosted_permission_deferral_preserves_every_driver_and_its_exit_code(self):
        self.driver("mxc-container")
        proof = {"lxc-unprivileged": "newuidmap: write to uid_map failed: Operation not permitted"}
        for code in (0, 1, 2):
            with self.host(outcome=code) as executed, patch("eng.build.check_task.os.geteuid", return_value=1000, create=True):
                self.assertEqual(code, check_task.execute("mxc-container", self.root, current_linux=True,
                                                      hosted_blockers=proof))
            env = executed[0][1]["env"]
            self.assertEqual("hosted-linux-integration", env["MXC_CI_VALIDATION_PROFILE"])
            self.assertEqual([], json.loads(env["MXC_CI_BACKEND_PROFILES"]))
            self.assertEqual(proof, json.loads(env["MXC_CI_HOSTED_BACKEND_BLOCKERS"]))
            self.assertEqual(set(CHECKS["mxc-container"]["backends"]),
                             set(json.loads(env["MXC_CI_DEFERRED_PROFILES"])))
        with self.host(missing=("lxc-create",)) as executed:
            self.assertEqual(2, check_task.execute("mxc-container", self.root, current_linux=True, hosted_blockers=proof))
        self.assertFalse(executed)

    def test_backend_presence_does_not_convert_a_blocked_or_failed_driver_to_success(self):
        self.driver("mxc-jvm-tests")
        with self.host(missing=("bwrap",)) as executed, contextlib.redirect_stderr(io.StringIO()) as output:
            self.assertEqual(2, check_task.execute("mxc-jvm-tests", self.root))
        self.assertEqual(1, len(executed))
        self.assertEqual(["lxc-unprivileged", "lxc-privileged"],
                         json.loads(executed[0][1]["env"]["MXC_CI_BACKEND_PROFILES"]))
        self.assertIn("bwrap", output.getvalue())
        with self.host(missing=("bwrap",), outcome=1), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(1, check_task.execute("mxc-jvm-tests", self.root))
        with self.host(missing=("bwrap", "lxc-start")) as executed, contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, check_task.execute("mxc-jvm-tests", self.root))
        self.assertEqual([], executed)
        for outcome, expected in ((2, "BLOCKED"), (1, "FAILED")):
            with self.subTest(outcome=outcome), self.host(outcome=outcome) as executed, contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(outcome, check_task.execute("mxc-jvm-tests", self.root))
            self.assertEqual(1, len(executed))
            self.assertIn(expected, output.getvalue())

    def test_pure_and_native_compilation_checks_do_not_require_sandbox_tools(self):
        self.driver("mxc-foundation")
        self.driver("mxc-native-build")
        self.driver("mxc-loader")
        with self.host(distribution="debian", version="13", libc=("glibc", "2.41"),
                       missing=("openssl", "bwrap", "lxc-start", "lxc-stop", "lxc-info")) as executed:
            self.assertEqual(0, check_task.execute("mxc-foundation", self.root))
        self.assertEqual(1, len(executed))
        for name in ("mxc-native-build", "mxc-loader"):
            with self.subTest(name=name), self.host(missing=("bwrap", "lxc-start", "lxc-stop", "lxc-info")) as executed:
                self.assertEqual(0, check_task.execute(name, self.root))
            self.assertEqual([], json.loads(executed[0][1]["env"]["MXC_CI_BACKEND_PROFILES"]))

    def test_unknown_or_wrong_native_machine_cannot_execute(self):
        self.driver("mxc-aot")
        with self.host(cpu="riscv64") as executed, contextlib.redirect_stderr(io.StringIO()) as output:
            self.assertEqual(2, check_task.execute("mxc-aot", self.root))
        self.assertEqual([], executed)
        self.assertIn("matching registered native CPU", output.getvalue())
        with self.host(cpu="aarch64") as executed, contextlib.redirect_stderr(io.StringIO()) as output:
            self.assertEqual(2, check_task.execute("mxc-aot", self.root, machine="linux"))
        self.assertEqual([], executed)
        self.assertIn("matching registered native CPU", output.getvalue())

    def test_windows_amd64_uses_its_native_lane_without_linux_tools(self):
        self.driver("mxc-native-build")
        with self.host(cpu="AMD64", system="Windows", missing=("openssl", "bwrap", "lxc-start")) as executed:
            self.assertEqual(0, check_task.execute("mxc-native-build", self.root))
        self.assertEqual(1, len(executed))
        self.assertEqual("windows-x86_64", executed[0][1]["env"]["MXC_CI_MACHINE"])
        self.assertEqual([], json.loads(executed[0][1]["env"]["MXC_CI_BACKEND_PROFILES"]))
        with self.host(cpu="ARM64", system="Windows") as executed, contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, check_task.execute("mxc-native-build", self.root, machine="windows-x86_64"))
        self.assertEqual([], executed)

    def test_documentation_requires_the_backend_selected_by_the_published_examples(self):
        self.driver("mxc-consumer-docs")
        with self.host(missing=("lxc-start",)) as executed:
            self.assertEqual(0, check_task.execute("mxc-consumer-docs", self.root))
        self.assertEqual(["bubblewrap"], json.loads(executed[0][1]["env"]["MXC_CI_BACKEND_PROFILES"]))

        with self.host(missing=("bwrap",)) as executed, contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, check_task.execute("mxc-consumer-docs", self.root))
        self.assertEqual([], executed)

    def test_hosted_cli_keeps_the_lxc_store_alive_through_the_driver(self):
        @contextlib.contextmanager
        def profile():
            with tempfile.TemporaryDirectory(dir=self.root) as directory:
                yield {"LXC_PATH": directory}, None

        def observed_execute(task, **options):
            self.assertEqual("mxc-compatibility", task)
            self.assertTrue(options["current_linux"])
            self.assertTrue(options["separate_consumers"])
            self.assertEqual({"bubblewrap": "namespace denied"}, options["hosted_blockers"])
            storage = Path(options["environment"]["LXC_PATH"])
            self.assertTrue(storage.is_dir())
            return 0

        with patch.object(sys, "argv", ["check_task.py", "mxc-compatibility", "--hosted", "--separate-consumers"]), \
                patch.object(check_task.platform, "system", return_value="Linux"), \
                patch.object(check_task, "hosted_lxc_profile", side_effect=profile), \
                patch.object(check_task, "hosted_backend_blockers", return_value={"bubblewrap": "namespace denied"}) as probes, \
                patch.object(check_task, "execute", side_effect=observed_execute):
            self.assertEqual(0, check_task.main())
        self.assertEqual(set(CHECKS["mxc-aot"]["backends"]), probes.call_args.args[0])
        self.assertFalse(Path(probes.call_args.kwargs["environment"]["LXC_PATH"]).exists())


if __name__ == "__main__":
    unittest.main()
