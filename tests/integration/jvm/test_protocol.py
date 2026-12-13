"""Controlled protocol negatives; these do not stand in for an SDK consumer run."""

import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("jvm_protocol_driver", Path(__file__).with_name("check.py"))
DRIVER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DRIVER)


class ReadbackProtocolTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.repository = self.root / "downloaded"
        self.directory = self.repository / "io/github/izuloom/korda/mxc/0.2.0"
        self.directory.mkdir(parents=True)
        for suffix in (".pom", ".jar", "-sources.jar", "-javadoc.jar"):
            (self.directory / ("mxc-0.2.0" + suffix)).write_bytes(("protocol fixture " + suffix).encode())
        self.jar = self.directory / "mxc-0.2.0.jar"
        self.values = {"MXC_CANDIDATE_PROTOCOL": "1", "MXC_CANDIDATE_REPOSITORY": str(self.repository),
                       "MXC_CANDIDATE_VERSION": "0.2.0", "MXC_CANDIDATE_SHA256": hashlib.sha256(self.jar.read_bytes()).hexdigest(),
                       "MXC_CANDIDATE_SOURCE": "a" * 40, "MXC_CANDIDATE_RESULT": str(self.root / "receipt.json")}

        self.product = SimpleNamespace(version="0.2.0", pom=self.jar.with_suffix(".pom"),
                                       sha256=self.values["MXC_CANDIDATE_SHA256"])

    def invoke(self, **updates):
        environment = {**self.values, **updates}
        with patch.dict(os.environ, environment, clear=True):
            return DRIVER.readback_context()

    def test_selects_only_downloaded_files_without_writing_success_receipt(self):
        context = self.invoke()
        self.assertEqual(context[1], self.repository)
        self.assertEqual(len(context[3]), 4)
        self.assertFalse(context[2].exists())

    def test_partial_protocol_never_falls_back_to_building_sdk(self):
        for name in self.values:
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.invoke(**{name: ""})

    def test_unknown_protocol_and_historical_hello_are_rejected(self):
        for key, value in (("MXC_CANDIDATE_PROTOCOL", "2"), ("MXC_CANDIDATE_VERSION", "0.1.0"),
                           ("MXC_CANDIDATE_VERSION", "../../escape"), ("MXC_CANDIDATE_SOURCE", "unreviewed")):
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                self.invoke(**{key: value})

    def test_main_jar_hash_mismatch_fails(self):
        self.jar.write_bytes(b"different public artifact")
        with self.assertRaises(ValueError):
            self.invoke()

    def test_missing_attachment_fails(self):
        (self.directory / "mxc-0.2.0-sources.jar").unlink()
        with self.assertRaises(ValueError):
            self.invoke()

    def test_symlink_escape_fails(self):
        source = self.directory / "mxc-0.2.0-javadoc.jar"
        moved = self.root / "outside.jar"
        source.rename(moved)
        source.symlink_to(moved)
        with self.assertRaises(ValueError):
            self.invoke()

    def test_existing_receipt_cannot_be_reused(self):
        Path(self.values["MXC_CANDIDATE_RESULT"]).write_text("{}")
        with self.assertRaises(ValueError):
            self.invoke()

    def test_conflicting_candidate_override_fails(self):
        other = self.root / "other.jar"
        other.write_bytes(self.jar.read_bytes())
        with self.assertRaises(ValueError):
            self.invoke(MXC_CANDIDATE_JAR=str(other))

    def test_only_full_backend_scope_can_attest_a_download(self):
        registered = DRIVER.CHECKS["mxc-jvm-tests"]["backends"]
        reasons = {registered[-1]: "Requires a provisioned root execution identity"}
        subset = dict(MXC_CI_BACKEND_PROFILES=json.dumps(registered[:-1]), MXC_CI_DEFERRED_PROFILES=json.dumps(reasons))
        full = dict(MXC_CI_BACKEND_PROFILES=json.dumps(registered), MXC_CI_DEFERRED_PROFILES="{}")
        self.assertIsNotNone(self.invoke(MXC_CI_VALIDATION_PROFILE="full", **full))
        for profile in ("local-linux-integration", "hosted-linux-integration"):
            for scope in (full, subset):
                with self.subTest(profile=profile, scope=scope), self.assertRaisesRegex(ValueError, "full JVM"):
                    self.invoke(MXC_CI_VALIDATION_PROFILE=profile, **scope)
        with self.assertRaisesRegex(ValueError, "full JVM"):
            self.invoke(**subset)
        self.assertFalse(Path(self.values["MXC_CANDIDATE_RESULT"]).exists())

    def test_malformed_scopes_cannot_hide_required_backends(self):
        environment = dict(MXC_CI_VALIDATION_PROFILE="local-linux-integration",
                           MXC_CI_BACKEND_PROFILES='["bubblewrap","lxc-unprivileged"]',
                           MXC_CI_DEFERRED_PROFILES='{"lxc-privileged":"requires root"}')
        for name, value in (
            ("MXC_CI_VALIDATION_PROFILE", "unknown"), ("MXC_CI_BACKEND_PROFILES", None),
            ("MXC_CI_BACKEND_PROFILES", '"bubblewrap"'), ("MXC_CI_BACKEND_PROFILES", '["other"]'),
            ("MXC_CI_BACKEND_PROFILES", '["bubblewrap","bubblewrap"]'), ("MXC_CI_DEFERRED_PROFILES", None),
            ("MXC_CI_DEFERRED_PROFILES", "{}"), ("MXC_CI_DEFERRED_PROFILES", "[]"),
            ("MXC_CI_DEFERRED_PROFILES", '{"lxc-privileged":" "}'), ("MXC_CI_DEFERRED_PROFILES", '{"other":"root"}'),
            ("MXC_CI_DEFERRED_PROFILES", '{"bubblewrap":"root","lxc-privileged":"root"}'),
            ("MXC_CI_DEFERRED_PROFILES", '{"lxc-privileged":"first","lxc-privileged":"second"}'),
        ):
            malformed = dict(environment)
            if value is None:
                del malformed[name]
            else:
                malformed[name] = value
            with self.subTest(name=name, value=value), patch.dict(os.environ, malformed, clear=True), self.assertRaises(ValueError):
                DRIVER.backend_scope()

    def test_scoped_success_and_independent_consumer_failures(self):
        scope = dict(MXC_CI_VALIDATION_PROFILE="local-linux-integration",
                     MXC_CI_BACKEND_PROFILES='["bubblewrap","lxc-unprivileged"]',
                     MXC_CI_DEFERRED_PROFILES='{"lxc-privileged":"euid=1000 requires root"}')
        for matrix, cp, expected in ((0, 0, 0), (2, 0, 2), (2, FileNotFoundError("compiled input missing"), 1)):
            with (self.subTest(matrix=matrix, cp=cp), patch.dict(os.environ, scope, clear=True),
                  patch.object(DRIVER, "ROOT", self.root), patch.object(subprocess, "run"),
                  patch.object(DRIVER, "java_tool", return_value="available"),
                  patch.object(DRIVER, "independent_candidate", return_value=(self.jar, str(self.jar), self.product)),
                  patch.object(DRIVER, "junit_matrix", return_value=matrix),
                  patch.object(DRIVER, "installed_consumer", side_effect=[cp, 0]) as smoke):
                self.assertEqual(DRIVER.main(), expected)
                self.assertEqual([call.kwargs["named"] for call in smoke.call_args_list], [False, True])
                receipt = json.loads((self.root / "target/jvm-integration/evidence.json").read_text())
                self.assertFalse(receipt["completeAcceptance"])
                self.assertEqual(receipt["deferredBackends"], {"lxc-privileged": "euid=1000 requires root"})
                self.assertEqual(receipt["selectedBackends"], ["bubblewrap", "lxc-unprivileged"])
                self.assertEqual(receipt["passedBackends"], receipt["selectedBackends"] if matrix == 0 else [])
                self.assertEqual(receipt["classpathRuntime"], cp == 0)
                self.assertTrue(receipt["jpmsRuntime"])

    def test_only_a_missing_tool_is_a_blocked_consumer(self):
        with patch.object(DRIVER, "java_tool", side_effect=FileNotFoundError("missing javac")):
            self.assertEqual(DRIVER.execute_case("JPMS", self.fail), 2)

    def test_missing_candidate_retires_previous_evidence(self):
        previous = self.root / "target/jvm-integration/evidence.json"
        previous.parent.mkdir(parents=True)
        previous.write_text('{"completeAcceptance": true}')
        (self.root / "tests").symlink_to(DRIVER.ROOT / "tests", target_is_directory=True)
        missing = self.root / "missing.jar"
        with (patch.dict(os.environ, {"MXC_CANDIDATE_JAR": str(missing)}, clear=True),
              patch.object(DRIVER, "ROOT", self.root), patch.object(subprocess, "run"),
              patch("sys.argv", ["check.py"]), self.assertRaises(FileNotFoundError) as failure):
            DRIVER.main()
        self.assertEqual(Path(failure.exception.filename), missing)
        self.assertFalse(previous.exists())

    def test_late_readback_failure_leaves_no_canonical_or_public_success(self):
        public = Path(self.values["MXC_CANDIDATE_RESULT"])
        local = self.root / "target/jvm-integration/evidence.json"
        def consumer(*args, named):
            if named:
                self.jar.with_suffix(".pom").write_bytes(b"changed after verification")
            return 0
        with (patch.dict(os.environ, self.values, clear=True), patch.object(DRIVER, "ROOT", self.root),
              patch.object(subprocess, "run"), patch.object(DRIVER, "java_tool", return_value="available"),
              patch.object(DRIVER, "independent_candidate", return_value=(self.jar, str(self.jar), self.product)),
              patch.object(DRIVER, "junit_matrix", return_value=0),
              patch.object(DRIVER, "installed_consumer", side_effect=consumer),
              self.assertRaisesRegex(AssertionError, "Downloaded artifacts changed")):
            DRIVER.main()
        self.assertFalse(local.exists())
        self.assertFalse(public.exists())

    def test_conflicting_public_receipt_is_preserved_before_any_cleanup(self):
        local = self.root / "target/jvm-integration/evidence.json"
        local.parent.mkdir(parents=True)
        local.write_bytes(b"existing public result")
        alias = self.root / "public.json"
        alias.symlink_to(local)
        for path in (local, alias):
            with (self.subTest(path=path), patch.object(DRIVER, "ROOT", self.root),
                  patch.dict(os.environ, dict(self.values, MXC_CANDIDATE_RESULT=str(path)), clear=True),
                  self.assertRaisesRegex(ValueError, "separate paths")):
                DRIVER.main()
            self.assertEqual(local.read_bytes(), b"existing public result")

    def test_checked_download_cannot_attest_a_changed_installed_copy(self):
        installed = self.root / "installed.jar"
        for protocol in ({}, self.values):
            installed.write_bytes(self.jar.read_bytes())
            def consumer(*args, named):
                if named:
                    installed.write_bytes(b"different installed bytes")
                return 0
            with (self.subTest(readback=bool(protocol)), patch.dict(os.environ, protocol, clear=True),
                  patch.object(DRIVER, "ROOT", self.root), patch.object(subprocess, "run"),
                  patch.object(DRIVER, "java_tool", return_value="available"),
                  patch.object(DRIVER, "independent_candidate", return_value=(installed, str(installed), self.product)),
                  patch.object(DRIVER, "junit_matrix", return_value=0),
                  patch.object(DRIVER, "installed_consumer", side_effect=consumer),
                  self.assertRaisesRegex(AssertionError, "Installed JVM consumer JAR changed")):
                DRIVER.main()
            self.assertEqual(hashlib.sha256(self.jar.read_bytes()).hexdigest(), self.product.sha256)
            self.assertFalse((self.root / "target/jvm-integration/evidence.json").exists())
            self.assertFalse(Path(self.values["MXC_CANDIDATE_RESULT"]).exists())

    def test_readback_requires_successful_junit_and_both_consumers(self):
        result = Path(self.values["MXC_CANDIDATE_RESULT"])
        for matrix, jpms in ((1, 0), (0, 1), (0, 0)):
            with (self.subTest(matrix=matrix, jpms=jpms), patch.dict(os.environ, self.values, clear=True),
                  patch.object(DRIVER, "ROOT", self.root), patch.object(subprocess, "run"),
                  patch.object(DRIVER, "java_tool", return_value="available"),
                  patch.object(DRIVER, "independent_candidate", return_value=(self.jar, str(self.jar), self.product)),
                  patch.object(DRIVER, "junit_matrix", return_value=matrix),
                  patch.object(DRIVER, "installed_consumer", side_effect=[0, jpms])):
                self.assertEqual(DRIVER.main(), int(bool(matrix or jpms)))
                self.assertEqual(result.exists(), matrix == jpms == 0)
                evidence = json.loads((self.root / "target/jvm-integration/evidence.json").read_text())
                self.assertEqual(evidence["completeAcceptance"], result.exists())
        self.assertEqual(json.loads(result.read_text())["executed_modes"], ["classpath", "jpms"])

    def test_dedicated_public_readback_executes_both_installed_modes_without_provisioning(self):
        expected = Path(self.values["MXC_CANDIDATE_RESULT"])
        for jpms in (1, 0):
            with (self.subTest(jpms=jpms), patch.dict(os.environ, self.values, clear=True),
                  patch.object(DRIVER, "ROOT", self.root),
                  patch.object(DRIVER, "backend_scope", side_effect=AssertionError("public smoke must not select backends")),
                  patch.object(DRIVER, "java_tool", return_value="available"),
                  patch.object(DRIVER, "independent_candidate", return_value=(self.jar, str(self.jar), self.product)) as install,
                  patch.object(DRIVER, "installed_consumer", side_effect=[0, jpms]) as smoke):
                self.assertEqual(DRIVER.main(["--readback"]), jpms)
                self.assertEqual(install.call_args.kwargs, {"attachments": True})
                self.assertEqual([call.kwargs["named"] for call in smoke.call_args_list], [False, True])
                self.assertEqual(expected.exists(), jpms == 0)
        self.assertEqual(json.loads(expected.read_text())["executed_modes"], ["classpath", "jpms"])


if __name__ == "__main__":
    unittest.main()
