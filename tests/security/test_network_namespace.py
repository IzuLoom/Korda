import os
import subprocess
import unittest
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch

import controls
import network_namespace as capability


class NetworkNamespaceTests(unittest.TestCase):
    denial = "unshare: write failed /proc/self/uid_map: Operation not permitted"
    native_message = ("Bubblewrap: user namespace startup exited during startup (exit status: 1): stderr: " + denial
                      + capability.SUPERVISOR_ADVICE)

    def test_both_real_tool_invocations_are_required(self):
        completed = subprocess.CompletedProcess([], 0, capability.READY, "")
        missing = subprocess.CompletedProcess([], 1, "", self.denial + "\n")
        with patch.object(subprocess, "run", side_effect=[completed, missing]) as run:
            result = capability.measured_refusal(os.environ)
        self.assertEqual(result["diagnostic"], self.denial)
        self.assertNotIn("--net", run.call_args_list[0].args[0])
        self.assertIn("--net", run.call_args_list[1].args[0])
        with patch.object(subprocess, "run", side_effect=[completed, completed]):
            self.assertIsNone(capability.measured_refusal(os.environ))

    def test_unrelated_tool_or_application_errors_are_not_grants(self):
        for status, stdout, stderr in ((1, "", "bad option"), (1, capability.READY, self.denial),
                                       (127, "", self.denial), (0, "", "")):
            with self.subTest(status=status, stdout=stdout, stderr=stderr), patch.object(
                    subprocess, "run", return_value=subprocess.CompletedProcess([], status, stdout, stderr)):
                with self.assertRaises(RuntimeError):
                    capability.measured_refusal(os.environ)

    def test_native_and_sdk_must_match_the_specific_prerequisite(self):
        native = {"status": 12, "nativeDetail": {"message": self.native_message}}
        out = "EXACT_SETUP 12 " + self.native_message + "\n"
        self.assertEqual(capability.confirm_refusal(out, native), self.native_message)
        for output, result in ((out.replace("permitted", "available"), native), (out, dict(native, status=11)),
                               (out, dict(native, exitCode=1))):
            with self.subTest(output=output, result=result), self.assertRaises(AssertionError):
                capability.confirm_refusal(output, result)
        unrelated = "Bubblewrap: failed to allocate a port. If unshare was refused, check AppArmor."
        with self.assertRaises(AssertionError):
            capability.confirm_refusal("EXACT_SETUP 12 " + unrelated, {"status": 12, "nativeDetail": {"message": unrelated}})

    def test_only_rule_network_controls_inherit_a_confirmed_grant_refusal(self):
        blocked = {"status": "blocked", "category": "permission", "reason": self.denial}
        passed = {"status": "passed"}
        for independent, timeout, expected in ((passed, True, "blocked"), (passed, False, "blocked"),
                                               ({"status": "failed"}, True, "failed")):
            with self.subTest(independent=independent, timeout=timeout), ExitStack() as mocks:
                mocks.enter_context(patch.object(controls.shutil, "which", side_effect=lambda name, path:
                                                 name != "timeout" or timeout))
                mocks.enter_context(patch.object(Path, "exists", return_value=True))
                mocks.enter_context(patch.object(capability, "permission", return_value=blocked))
                ingress = mocks.enter_context(patch.object(controls.network_services, "ingress_controls",
                                                           return_value=independent))
                mixed = mocks.enter_context(patch.object(controls.network_services, "mixed_proxy_control",
                                                         return_value=passed))
                tcp = mocks.enter_context(patch.object(controls, "tcp_control"))
                network = controls.network_controls(None, [], {"PATH": ""}, None, None, "bubblewrap", None)
            self.assertEqual(network["status"], expected)
            self.assertEqual(network.get("category"), "permission" if independent == passed and timeout else None)
            for key in ("tcp", "cidr", "portRange", "dns", "missingFirewallTool"):
                self.assertEqual(network[key], blocked)
            for key in ("ordinaryOrigin", "proxyStillWorking"):
                self.assertEqual(network["proxy"][key], blocked)
            self.assertEqual(network["providerLifetime"].get("category"), "permission" if timeout else None)
            self.assertEqual(network["mixedProxyConfiguration"], passed)
            ingress.assert_called_once()
            mixed.assert_called_once()
            tcp.assert_not_called()

    def test_unknown_tail_or_extra_error_cannot_be_hidden(self):
        for genuine in (self.native_message, capability.PROBE_ERROR):
            native = {"status": 12, "nativeDetail": {"message": genuine}}
            self.assertEqual(capability.confirm_refusal("EXACT_SETUP 12 " + genuine, native), genuine)
            for changed in (genuine + ". If the policy is wrong", genuine + "\nUnexpected second error",
                            genuine.replace("Ubuntu", "Debian").replace("If unshare", "If something else")):
                with self.subTest(detail=changed), self.assertRaises(AssertionError):
                    capability.confirm_refusal("EXACT_SETUP 12 " + changed.replace("\n", " "),
                                               {"status": 12, "nativeDetail": {"message": changed}})
