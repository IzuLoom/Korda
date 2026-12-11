"""Keep build-input acquisition separate from execution and platform evidence."""

import contextlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

CI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CI))
import checks
import prepare
import run


class PreparationTests(unittest.TestCase):
    def test_resolute_retains_signed_mirror_and_snapshot_and_requests_both_architectures(self):
        text = ("Types: deb\nURIs: mirror+file:/etc/apt/apt-mirrors.txt\n"
                "Suites: resolute resolute-updates resolute-security\nComponents: main universe\n"
                "Architectures: amd64\nArchitectures-Remove: arm64\nSnapshot: enable\n"
                "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n")
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "ubuntu.sources"
            self.assertIsNone(prepare.resolute_sources(path))
            path.write_text(text)
            source = prepare.resolute_sources(path)
            self.assertEqual(source, text.replace("Architectures: amd64\nArchitectures-Remove: arm64\n", "")
                             + "Architectures-Add: amd64 arm64\n")
            self.assertEqual(text, path.read_text())
            for override in ("Trusted: yes", "Allow-Insecure: true", "Allow-Weak: 1"):
                path.write_text(text + override + "\n")
                self.assertIsNone(prepare.resolute_sources(path))
            path.write_text(text.replace("ubuntu-archive-keyring", "another-keyring"))
            self.assertIsNone(prepare.resolute_sources(path))

    def test_native_architecture_selection_keeps_existing_and_requires_real_foreign_packages(self):
        rows = ("libssl-dev:amd64\tinstalled\t3.5.5-1ubuntu3.8\tamd64v3\n"
                "libssl-dev:arm64\tconfig-files\t3.5.5-1ubuntu3\t\n"
                "acl:arm64\tinstalled\t2.3.2-2\t\nworker-tools:all\tinstalled\t1.4\t\n")
        with patch.object(prepare, "command", return_value=rows, create=True):
            installed = prepare.installed_versions(["acl", "libssl-dev", "libssl-dev:arm64", "worker-tools"], "amd64")
        self.assertEqual(installed, {"libssl-dev": {"version": "3.5.5-1ubuntu3.8", "architectureVariant": "amd64v3"},
                                     "worker-tools": {"version": "1.4", "architectureVariant": None}})

    @patch("prepare.pwd.getpwnam", return_value=SimpleNamespace(pw_gid=65534))
    def test_apt_reads_its_copy_outside_the_private_checkout(self, _account):
        with tempfile.TemporaryDirectory() as temp, patch.object(prepare, "run") as run:
            checkout = Path(temp)
            checkout.chmod(0o700)
            source = checkout / "system.sources"
            source.write_text("signed source fixture")
            with self.assertRaisesRegex(ValueError, "controlled failure"):
                with prepare.apt_inputs(source, ["sudo", "-n"]) as options:
                    lists = Path(next(v.split("=", 1)[1] for v in options if v.startswith("Dir::State::lists=")))
                    copy = Path(next(v.split("=", 1)[1] for v in options if v.startswith("Dir::Etc::sourcelist=")))
                    root = copy.parent
                    self.assertEqual(root.parent, Path("/var/tmp"))
                    self.assertEqual(lists.parent, root)
                    self.assertEqual(copy.read_text(), source.read_text())
                    self.assertEqual([p.stat().st_mode & 0o777 for p in (root, copy, lists)], [0o710, 0o640, 0o750])
                    raise ValueError("controlled failure")
            self.assertEqual(checkout.stat().st_mode & 0o777, 0o700)
            self.assertFalse(root.exists())
            group = str(prepare.pwd.getpwnam("_apt").pw_gid)
            self.assertEqual(run.call_args_list[0].args[0], ["sudo", "-n", "chgrp", "--", group, root, copy, lists])
            self.assertEqual(run.call_args.args[0], ["sudo", "-n", "rm", "-rf", "--", lists])

    @patch("prepare.pwd.getpwnam", return_value=SimpleNamespace(pw_gid=65534))
    def test_missing_foreign_index_stops_before_install(self, _account):
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(prepare.platform, "freedesktop_os_release", return_value={"ID": "ubuntu", "VERSION_CODENAME": "resolute"}), \
                patch.object(prepare, "installed_versions", return_value={"libssl-dev": {"version": "3.5.5"}}), \
                patch.object(prepare, "command", return_value="", create=True), patch.object(prepare, "run") as run:
            with self.assertRaisesRegex(RuntimeError, "No signed distribution index provides libssl-dev:arm64"):
                prepare.system_packages(Path(directory), "x86_64")
            self.assertFalse(any("install" in call.args[0] for call in run.call_args_list))

    def test_hosted_probe_recognizes_runner_namespace_denial_only(self):
        denied = "bwrap: loopback: Failed RTM_NEWADDR: Operation not permitted"
        self.assertEqual(denied, prepare.namespace_denial(denied))
        for message in ("compile: Permission denied", "lxc: image download failed",
                        "bwrap: loopback: invalid argument", "working directory: operation not permitted"):
            self.assertIsNone(prepare.namespace_denial(message))
        for result, expected in ((0, {}), (1, {"bubblewrap": "bwrap exited 1: " + denied})):
            fake = subprocess.CompletedProcess([], result, stdout="", stderr=denied)
            with patch("prepare.shutil.which", return_value="/usr/bin/bwrap"), \
                    patch("prepare.subprocess.run", return_value=fake) as probe:
                self.assertEqual(expected, prepare.hosted_backend_blockers({"bubblewrap"}))
            self.assertIn("--unshare-net", probe.call_args.args[0])

    def test_hosted_mapping_uses_only_ids_already_assigned_to_the_runner(self):
        with tempfile.TemporaryDirectory() as directory:
            assignments = Path(directory) / "subuid"
            assignments.write_text("another:900000:65536\nrunner:100000:128\n1234:200000:8192\n")
            self.assertEqual((200000, 8192), prepare.delegated_range(assignments, "runner", 1234))
            self.assertIsNone(prepare.delegated_range(assignments, "unassigned", 4321))

    def test_disposable_lxc_defaults_use_existing_ids_and_leave_existing_files_intact(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.ExitStack() as scope:
            local = Path(directory)
            config = local / ".config/lxc/default.conf"
            scope.enter_context(patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "github-hosted"}))
            scope.enter_context(patch("prepare.os.geteuid", return_value=1234))
            scope.enter_context(patch("prepare.pwd.getpwuid", return_value=type("User", (), {"pw_name": "runner"})()))
            scope.enter_context(patch("prepare.shutil.which", return_value="/usr/bin/lxc-config"))
            scope.enter_context(patch("prepare.Path.home", return_value=local))
            scope.enter_context(patch("prepare.subprocess.check_output", side_effect=lambda args, **kwargs: str(config if args[-1] == "lxc.default_config" else local)))
            with patch("prepare.delegated_range", side_effect=[(100000, 65536), (200000, 8192)]):
                with prepare.hosted_lxc_profile() as (environment, blocker):
                    self.assertIsNone(blocker)
                    self.assertIn("lxc.idmap = u 0 100000 65536", config.read_text())
                    self.assertIn("lxc.idmap = g 0 200000 8192", config.read_text())
                    self.assertIn("lxc.net.0.type = empty", config.read_text())
                    self.assertIn("lxc.init.cmd = /usr/bin/sleep infinity", config.read_text().splitlines())
                    self.assertEqual("100000", environment["MXC_TEST_LXC_ROOT_UID"])
                    storage = Path(environment["LXC_PATH"])
                    self.assertTrue(storage.is_dir())
            self.assertFalse(config.exists())
            self.assertFalse(storage.exists())
            with patch("prepare.delegated_range", return_value=None):
                with prepare.hosted_lxc_profile() as (environment, blocker):
                    self.assertEqual({}, environment)
                    self.assertIn("/etc/subuid", blocker)
            config.write_text("existing user profile")
            with prepare.hosted_lxc_profile() as (_, blocker):
                self.assertIsNone(blocker)
            self.assertEqual("existing user profile", config.read_text())

    def test_bootstrap_has_no_native_or_abi_owner_requirement(self):
        with patch.object(prepare, "run") as execute:
            self.assertEqual({}, prepare.prepare(check="mxc-ci", install_system=True))
            self.assertEqual({}, prepare.prepare(check="mxc-foundation", install_system=True))
        execute.assert_not_called()

    def test_exact_default_command_never_installs_tools(self):
        with patch("checks.command_for", return_value=["controlled-driver"]), \
                patch("checks.prerequisites", return_value={}), patch("prepare.prepare") as provision, \
                patch("checks.subprocess.run", return_value=subprocess.CompletedProcess([], 0)):
            self.assertEqual(0, checks.execute("mxc-foundation"))
        provision.assert_not_called()

    def test_preparation_precedes_tool_checks_and_preserves_driver_environment(self):
        order = []

        def prerequisite(name, machine, **options):
            order.append("host" if options.get("verify_tools") is False else "tools")

        def provision(**options):
            self.assertEqual({"check": "mxc-foundation", "install_system": True}, options)
            order.append("prepare")
            return {"MXC_SOURCE_DIR": "/controlled/verified-source"}

        def driver(arguments, *, cwd, env):
            order.append("driver")
            self.assertEqual("/controlled/verified-source", env["MXC_SOURCE_DIR"])
            self.assertEqual("linux", env["MXC_CI_MACHINE"])
            self.assertEqual(os.environ.get("PATH"), env.get("PATH"))
            return subprocess.CompletedProcess(arguments, 0)

        with patch("checks.command_for", return_value=["controlled-driver"]), \
                patch("checks.prerequisites", side_effect=prerequisite), \
                patch("prepare.prepare", side_effect=provision), \
                patch("checks.subprocess.run", side_effect=driver):
            self.assertEqual(0, checks.execute("mxc-foundation", machine="linux", prepare_inputs=True, install_system=True))
        self.assertEqual(["host", "prepare", "tools", "driver"], order)

    def test_download_or_build_failure_is_not_an_environment_skip(self):
        for failure in (RuntimeError("TLS download failed after retries"), FileNotFoundError("target compiler missing")):
            with self.subTest(failure=failure), patch("checks.command_for", return_value=["controlled-driver"]), \
                    patch("checks.prerequisites", return_value={}), patch("prepare.prepare", side_effect=failure), \
                    patch("checks.subprocess.run") as driver, contextlib.redirect_stderr(io.StringIO()) as output:
                self.assertEqual(1, checks.execute("mxc-foundation", prepare_inputs=True))
                self.assertIn("FAILED", output.getvalue())
            driver.assert_not_called()

    def test_confirmed_provisioning_permission_denial_remains_blocked(self):
        with patch("checks.command_for", return_value=["controlled-driver"]), \
                patch("checks.prerequisites", return_value={}), patch("prepare.prepare", side_effect=PermissionError("package-manager privileges absent")), \
                patch("checks.subprocess.run") as driver, contextlib.redirect_stderr(io.StringIO()) as output:
            self.assertEqual(2, checks.execute("mxc-foundation", machine="linux", prepare_inputs=True, install_system=True))
            self.assertIn("BLOCKED", output.getvalue())
        driver.assert_not_called()

    def test_wrong_cpu_blocks_before_any_download_or_driver(self):
        with patch("checks.command_for", return_value=["controlled-driver"]), \
                patch("checks.platform.system", return_value="Linux"), \
                patch("checks.platform.machine", return_value="aarch64"), \
                patch("prepare.prepare") as provision, contextlib.redirect_stderr(io.StringIO()) as output:
            self.assertEqual(2, checks.execute("mxc-native-build", machine="linux-x86_64", prepare_inputs=True))
            self.assertIn("matching CPU", output.getvalue())
        provision.assert_not_called()

    @patch("run.platform.system", return_value="Linux")
    def test_cli_setup_is_explicit_and_does_not_change_named_selection(self, _system):
        with patch.object(sys, "argv", ["run.py", "--check", "mxc-ci", "--prepare", "--install-system"]), \
                patch("run.execute", return_value=0) as execute:
            self.assertEqual(0, run.main())
        execute.assert_called_once_with("mxc-ci", machine=None, prepare_inputs=True, install_system=True)
        with patch.object(sys, "argv", ["run.py", "--check", "mxc-ci", "--prepare", "--install-system", "--list"]), \
                patch("run.execute") as execute, contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, run.main())
        execute.assert_not_called()


if __name__ == "__main__":
    unittest.main()
