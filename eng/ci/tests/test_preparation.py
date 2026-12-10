"""Keep build-input acquisition separate from execution and platform evidence."""

import contextlib
import io
import os
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

CI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CI))
import checks
import prepare
import run


class PreparationTests(unittest.TestCase):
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
            self.assertEqual(0, checks.execute("mxc-foundation", prepare_inputs=True, install_system=True))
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
            self.assertEqual(2, checks.execute("mxc-foundation", prepare_inputs=True, install_system=True))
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

    def test_cli_setup_is_explicit_and_does_not_change_named_selection(self):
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
