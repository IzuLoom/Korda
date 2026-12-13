"""Keep build-input acquisition separate from execution and platform evidence."""

import contextlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[3]))
from eng.build import check_task, prepare


class PreparationTests(unittest.TestCase):
    def test_resolute_retains_signed_mirror_snapshot_and_native_architecture(self):
        text = ("Types: deb\nURIs: mirror+file:/etc/apt/apt-mirrors.txt\n"
                "Suites: resolute resolute-updates resolute-security\nComponents: main universe\n"
                "Architectures: amd64\nArchitectures-Remove: arm64\nSnapshot: enable\n"
                "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n")
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "ubuntu.sources"
            self.assertIsNone(prepare.resolute_sources(path))
            path.write_text(text)
            source = prepare.resolute_sources(path)
            self.assertEqual(text, source)
            self.assertEqual(text, path.read_text())
            for override in ("Trusted: yes", "Allow-Insecure: true", "Allow-Weak: 1"):
                path.write_text(text + override + "\n")
                self.assertIsNone(prepare.resolute_sources(path))
            path.write_text(text.replace("ubuntu-archive-keyring", "another-keyring"))
            self.assertIsNone(prepare.resolute_sources(path))

    def test_native_architecture_selection_keeps_native_and_neutral_packages(self):
        rows = ("libssl-dev:amd64\tinstalled\t3.5.5-1ubuntu3.8\tamd64v3\n"
                "libssl-dev:arm64\tconfig-files\t3.5.5-1ubuntu3\t\n"
                "acl:arm64\tinstalled\t2.3.2-2\t\nworker-tools:all\tinstalled\t1.4\t\n")
        with patch.object(prepare, "command", return_value=rows, create=True):
            installed = prepare.installed_versions(["acl", "libssl-dev", "worker-tools"], "amd64")
        self.assertEqual(installed, {"libssl-dev": {"version": "3.5.5-1ubuntu3.8", "architectureVariant": "amd64v3"},
                                     "worker-tools": {"version": "1.4", "architectureVariant": None}})

    @unittest.skipUnless(sys.platform.startswith("linux"), "Requires Linux package-manager users")
    @patch("eng.build.prepare.pwd.getpwnam", return_value=SimpleNamespace(pw_gid=65534))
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

    @unittest.skipUnless(os.name == "posix", "Requires POSIX package-manager user IDs")
    def test_install_only_requests_native_package_inputs(self):
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(prepare.platform, "freedesktop_os_release", return_value={"ID": "ubuntu", "VERSION_CODENAME": "resolute"}), \
                patch.object(prepare, "installed_versions", return_value={}), \
                patch.object(prepare, "apt_inputs", return_value=contextlib.nullcontext([])), \
                patch.object(prepare, "command", return_value="", create=True), patch.object(prepare, "run") as run:
            receipt = prepare.system_packages(Path(directory))
        self.assertIn("libssl-dev", receipt["packagesRequested"])
        self.assertTrue(all("arm64" not in package for package in receipt["packagesRequested"]))
        self.assertFalse(any("--add-architecture" in call.args[0] for call in run.call_args_list))

    def test_hosted_probe_recognizes_runner_namespace_denial_only(self):
        denied = "bwrap: loopback: Failed RTM_NEWADDR: Operation not permitted"
        self.assertEqual(denied, check_task.namespace_denial(denied))
        for message in ("compile: Permission denied", "lxc: image download failed",
                        "bwrap: loopback: invalid argument", "working directory: operation not permitted"):
            self.assertIsNone(check_task.namespace_denial(message))
        for result, expected in ((0, {}), (1, {"bubblewrap": "bwrap exited 1: " + denied})):
            fake = subprocess.CompletedProcess([], result, stdout="", stderr=denied)
            with patch("eng.build.check_task.shutil.which", return_value="/usr/bin/bwrap"), \
                    patch("eng.build.check_task.subprocess.run", return_value=fake) as probe:
                self.assertEqual(expected, check_task.hosted_backend_blockers({"bubblewrap"}))
            self.assertIn("--unshare-net", probe.call_args.args[0])

    def test_hosted_mapping_uses_only_ids_already_assigned_to_the_runner(self):
        with tempfile.TemporaryDirectory() as directory:
            assignments = Path(directory) / "subuid"
            assignments.write_text("another:900000:65536\nrunner:100000:128\n1234:200000:8192\n")
            self.assertEqual((200000, 8192), check_task.delegated_range(assignments, "runner", 1234))
            self.assertIsNone(check_task.delegated_range(assignments, "unassigned", 4321))

    @unittest.skipUnless(sys.platform.startswith("linux"), "Requires Linux subordinate user IDs")
    def test_disposable_lxc_defaults_use_existing_ids_and_leave_existing_files_intact(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.ExitStack() as scope:
            local = Path(directory)
            config = local / ".config/lxc/default.conf"
            scope.enter_context(patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "github-hosted"}))
            scope.enter_context(patch("eng.build.check_task.os.geteuid", return_value=1234))
            scope.enter_context(patch("eng.build.check_task.pwd.getpwuid", return_value=type("User", (), {"pw_name": "runner"})()))
            scope.enter_context(patch("eng.build.check_task.shutil.which", return_value="/usr/bin/lxc-config"))
            scope.enter_context(patch("eng.build.check_task.Path.home", return_value=local))
            scope.enter_context(patch("eng.build.check_task.subprocess.check_output", side_effect=lambda args, **kwargs: str(config if args[-1] == "lxc.default_config" else local)))
            with patch("eng.build.check_task.delegated_range", side_effect=[(100000, 65536), (200000, 8192)]):
                with check_task.hosted_lxc_profile() as (environment, blocker):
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
            with patch("eng.build.check_task.delegated_range", return_value=None):
                with check_task.hosted_lxc_profile() as (environment, blocker):
                    self.assertEqual({}, environment)
                    self.assertIn("/etc/subuid", blocker)
            config.write_text("existing user profile")
            with check_task.hosted_lxc_profile() as (_, blocker):
                self.assertIsNone(blocker)
            self.assertEqual("existing user profile", config.read_text())

    def test_foundation_needs_no_native_or_abi_tools(self):
        with patch.object(prepare, "run") as execute:
            self.assertEqual({}, prepare.prepare(check="mxc-foundation", install_system=True))
        execute.assert_not_called()

    def test_cli_supplies_an_explicit_environment_without_launching_a_driver(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary) / "inputs" / "environment.json"
            arguments = ["prepare.py", "--check", "mxc-abi-generator", "--environment-file", str(output)]
            overrides = {"MXC_SOURCE_DIR": "/controlled/fixed-source", "PATH": "/controlled/bin"}
            for flags, install in (([], False), (["--install-system"], True)):
                with self.subTest(install=install), patch.object(sys, "argv", arguments + flags), \
                        patch.object(prepare, "prepare", return_value=overrides) as provision:
                    self.assertEqual(0, prepare.main())
                provision.assert_called_once_with(check="mxc-abi-generator", install_system=install,
                                                  tool_root=None, source=None, cyclone_source=None)
                self.assertEqual(overrides, json.loads(output.read_text(encoding="utf-8")))


if __name__ == "__main__":
    unittest.main()
