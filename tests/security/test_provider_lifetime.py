import fcntl
import hashlib
from pathlib import Path
import tempfile
import unittest

import network_services
import provider_lifetime as lifetime


class ProviderLifetimeTests(unittest.TestCase):
    def test_distinguishes_normal_and_bounded_observations(self):
        digest = hashlib.sha256(network_services.MARKER).hexdigest()
        normal = {"status": 0, "exitCode": 0, "timedOut": False, "stdoutBytes": len(network_services.MARKER), "stdoutSha256": digest}
        for api, passed, lost in (("sdk", [f"EXACT_STDOUT {len(network_services.MARKER)} {digest}",
                                           "EXACT_RESULT 0 " + network_services.MARKER.decode().strip()], ["EXACT_SETUP 12"]),
                                  ("native", normal, {"runtimeStatus": 12, "stage": "finalization"})):
            lifetime.verify_observation(api, passed, False)
            lifetime.verify_observation(api, lost, True)
            with self.assertRaises(AssertionError):
                lifetime.verify_observation(api, passed, True)
        with self.assertRaises(AssertionError):
            lifetime.verify_observation("native", {"status": 12}, True)
        with self.assertRaises(AssertionError):
            lifetime.verify_observation("native", {**normal, "timedOut": True}, False)

    def test_live_or_corrupt_workload_is_never_counted_as_terminated(self):
        with tempfile.TemporaryDirectory() as temp:
            lease, done = (Path(temp) / n for n in ("active", "done"))
            lease.touch()
            with lease.open("r+b") as child:
                fcntl.flock(child, fcntl.LOCK_EX)
                with self.assertRaises(BlockingIOError):
                    lifetime.completed_workload(lease, done, True)
            self.assertFalse(lifetime.completed_workload(lease, done, True))
            done.write_text("partial")
            for bounded in (False, True):
                with self.assertRaises(AssertionError):
                    lifetime.completed_workload(lease, done, bounded)
            done.write_text("done")
            self.assertTrue(lifetime.completed_workload(lease, done, False))

    def test_missing_prerequisite_names_the_affected_case(self):
        with tempfile.TemporaryDirectory() as temp:
            observed = lifetime.check(None, [], {"PATH": temp}, Path(temp), Path(temp), None)
            self.assertEqual(observed["status"], "blocked")
            self.assertIn("slirp4netns", observed["reason"])
