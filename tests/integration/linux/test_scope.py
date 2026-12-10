"""Exercise registry scope and exit precedence without claiming a real backend."""
from contextlib import nullcontext, redirect_stderr
from io import StringIO
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import check


class ParityScopeTest(unittest.TestCase):
    def test_driver_classifies_only_observed_host_and_java_prerequisites(self):
        tools = check.support.java_support()
        with tempfile.TemporaryDirectory() as temp:
            missing = Path(temp) / "removed-candidate.jar"
            with (patch.dict(os.environ, {"MXC_CANDIDATE_JAR": str(missing), "JAVA_HOME": temp}, clear=True),
                  patch("sys.argv", ["check.py", "--output", temp]), patch.object(check.subprocess, "run"),
                  redirect_stderr(StringIO()) as log):
                self.assertEqual(check.main(), 1)
                self.assertIn(str(missing), log.getvalue())
                for tool in ("java", "javac", "native-image"):
                    with self.subTest(tool=tool), patch.object(check, "run", side_effect=lambda **kw: tools.java_tool(tool)):
                        self.assertEqual(check.main(), 2)
                        self.assertIn("Required Java 25 tool is unavailable: " + tool, log.getvalue())
                with patch.object(check.support.platform, "machine", return_value="unsupported"):
                    with self.assertRaises(FileNotFoundError) as unavailable:
                        check.support.host()
                    self.assertTrue(check.support.missing_prerequisite(unavailable.exception))
                self.assertFalse(check.support.missing_prerequisite(FileNotFoundError("unrelated missing tool")))

    def test_retry_removes_observations_before_validating_scope_and_candidate(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            receipt = output / "evidence.json"
            lane = output / "bubblewrap" / "native-image"
            requests = lane / "requests"
            requests.mkdir(parents=True)
            files = [lane / "java-observations.json", lane / "native-observations.json", requests / "baseline.json"]

            def completed(*args):
                for path in files:
                    path.write_text("{}")
                return 0, {"completeHostLane": True}

            for profile, message in (("full", "missing.jar"), ("invalid", "Unknown")):
                with self.subTest(profile=profile):
                    with patch.object(check, "measure", side_effect=completed):
                        self.assertEqual(check.run(output=output), (0, {"completeHostLane": True}))
                    self.assertTrue(all(path.is_file() for path in files))
                    environment = {"MXC_CANDIDATE_JAR": str(output / "missing.jar"),
                                   "MXC_CI_VALIDATION_PROFILE": profile}
                    with patch.dict(os.environ, environment, clear=True):
                        with self.assertRaises((FileNotFoundError, ValueError)):
                            check.run(output=output)
                    failed = json.loads(receipt.read_text())
                    self.assertEqual(failed["status"], "failed")
                    self.assertFalse(failed["completeHostLane"])
                    self.assertIn(message, failed["reason"])
                    self.assertFalse(any(path.exists() for path in files))

    def test_invalid_explicit_scope_clears_the_old_receipt(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            receipt = output / "evidence.json"
            for option, value in (("--backend", "unknown"), ("--mode", "unknown"), ("--backend", ""), ("--mode", "")):
                with self.subTest(option=option, value=value):
                    receipt.write_text('{"completeHostLane": true}')
                    with (patch("sys.argv", ["check.py", "--output", temp, option, value]),
                          patch.object(check.subprocess, "run"), redirect_stderr(StringIO())):
                        self.assertEqual(check.main(), 1)
                    failed = json.loads(receipt.read_text())
                    self.assertEqual(failed["status"], "failed")
                    self.assertFalse(failed["completeHostLane"])
                    self.assertIn("Invalid or duplicate", failed["reason"])

    def test_an_active_output_owner_retains_its_evidence(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            receipt = output / "evidence.json"
            with (output / "parity.lock").open("a") as owner:
                check.fcntl.flock(owner, check.fcntl.LOCK_EX)
                receipt.write_text("current owner")
                with self.assertRaises(BlockingIOError):
                    check.run(output=output)
                self.assertEqual(receipt.read_text(), "current owner")

    def run_lanes(self, scope, selected, deferred, *, failure=None, profiles=None, modes=None, error=None):
        environment = {"MXC_CI_VALIDATION_PROFILE": scope, "MXC_CI_BACKEND_PROFILES": json.dumps(selected),
                       "MXC_CI_DEFERRED_PROFILES": json.dumps(deferred)}
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            resource = root / "resource"
            resource.write_bytes(b"fixture")
            def lane(tools, junit, binary, reference, child, output, host, profile, mode, *args, **options):
                if (profile, mode) == failure:
                    raise error if error is not None else AssertionError("controlled failure")
                return {"status": "passed", "positiveBackendAcceptance": not options.get("lifecycle_only", False)}

            with (patch.dict(os.environ, environment, clear=True),
                  patch.object(check.support, "candidate", return_value=(None, None, None, None, {"host": {}})),
                  patch.object(check, "build", return_value=(None, None, resource)), patch.object(check.support, "workload"),
                  patch.object(check, "Reference"), patch.object(check.support, "backend_missing", return_value=None),
                  patch.object(check, "profile_fixture", return_value=nullcontext((resource, root))),
                  patch.object(check, "run_lane", side_effect=lane)):
                status, receipt = check.run(profiles=profiles, modes=modes, output=root)
                self.assertEqual(json.loads((root / "evidence.json").read_text()), receipt)
                return status, receipt

    def test_current_host_retains_each_mode_and_requires_a_positive_local_backend(self):
        reasons = {"lxc-privileged": "euid=1000 requires root"}
        status, receipt = self.run_lanes("local-linux-integration", list(check.PROFILES[:2]), reasons)
        self.assertEqual(status, 0)
        self.assertEqual(receipt["deferredBackends"], reasons)
        self.assertFalse(receipt["completeHostLane"])
        for mode in ("jvm", "native-image"):
            self.assertEqual(receipt["lanes"]["lxc-privileged/" + mode]["reason"], reasons["lxc-privileged"])
            self.assertTrue(receipt["lanes"]["lxc-unprivileged/" + mode]["positiveBackendAcceptance"])

        unavailable = dict.fromkeys(check.PROFILES, "observed unavailable")
        for scope, expected in (("local-linux-integration", 2), ("hosted-linux-integration", 0)):
            with self.subTest(scope=scope):
                status, receipt = self.run_lanes(scope, [], unavailable)
                self.assertEqual(status, expected)
                self.assertFalse(receipt["completeHostLane"])
                self.assertTrue(all(receipt["lanes"]["lifecycle/" + mode]["status"] == "passed"
                                    for mode in ("jvm", "native-image")))
                failed, evidence = self.run_lanes(scope, [], unavailable, failure=("lifecycle", "jvm"))
                self.assertEqual(failed, 1)
                self.assertEqual(evidence["lanes"]["lifecycle/native-image"]["status"], "passed")

    def test_missing_required_observation_fails_and_other_lanes_execute(self):
        with tempfile.TemporaryDirectory() as temp:
            missing = Path(temp) / "requests" / "baseline.json"
            with self.assertRaises(FileNotFoundError) as caught:
                missing.read_text()
            status, evidence = self.run_lanes("full", list(check.PROFILES), {}, failure=("bubblewrap", "jvm"),
                                              error=caught.exception)
            self.assertEqual(status, 1)
            self.assertEqual(evidence["lanes"]["bubblewrap/jvm"]["status"], "failed")
            self.assertIn("baseline.json", evidence["lanes"]["bubblewrap/jvm"]["reason"])
            self.assertEqual(evidence["lanes"]["lxc-privileged/native-image"]["status"], "passed")
            status, evidence = self.run_lanes("full", list(check.PROFILES), {}, failure=("bubblewrap", "jvm"),
                                              error=check.BackendFixtureUnavailable("required fixture unavailable"))
            self.assertEqual(status, 2)
            self.assertEqual(evidence["lanes"]["bubblewrap/jvm"]["status"], "blocked")

    def test_full_scope_and_explicit_requests(self):
        with patch.object(check.shutil, "which", return_value="/available"):
            with self.assertRaisesRegex(ValueError, "cannot omit available"):
                self.run_lanes("full", ["bubblewrap"], {})
        with patch.object(check.shutil, "which", return_value=None):
            status, evidence = self.run_lanes("full", ["bubblewrap"], {})
            self.assertEqual(status, 2)
            self.assertEqual(evidence["lanes"]["lxc-unprivileged/jvm"]["status"], "blocked")
        status, evidence = self.run_lanes("full", list(check.PROFILES), {})
        self.assertEqual(status, 0)
        self.assertTrue(evidence["completeHostLane"])
        status, evidence = self.run_lanes("full", list(check.PROFILES), {}, modes=["jvm"])
        self.assertEqual(status, 0)
        self.assertFalse(evidence["completeHostLane"])
        status, evidence = self.run_lanes("hosted-linux-integration", [], {}, profiles=["lxc-privileged"])
        self.assertEqual((status, evidence["validationProfile"], len(evidence["lanes"])), (0, "explicit", 2))

    def test_invalid_selections_and_lane_failure(self):
        for selected, deferred in ((["bubblewrap"], {}), (["bubblewrap", "bubblewrap"], {}),
                                   (["unknown"], {}), (["bubblewrap"], dict.fromkeys(check.PROFILES, "reason")),
                                   ([], dict.fromkeys(check.PROFILES, " "))):
            with self.subTest(selected=selected, deferred=deferred), self.assertRaises(ValueError):
                self.run_lanes("local-linux-integration", selected, deferred)
        reasons = {"lxc-privileged": "requires root"}
        status, receipt = self.run_lanes("local-linux-integration", list(check.PROFILES[:2]), reasons,
                                         failure=("bubblewrap", "jvm"))
        self.assertEqual(status, 1)
        self.assertEqual(receipt["lanes"]["lxc-unprivileged/native-image"]["status"], "passed")
        self.assertFalse(receipt["completeHostLane"])
