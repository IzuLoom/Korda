"""Classify mount setup independently of command execution and loader failures."""

import subprocess
import unittest

from check import namespace_failure


class NamespaceFailureTest(unittest.TestCase):
    def test_only_observed_setup_failures_are_eligible(self):
        cases = (
            (1, "", "unshare: write failed /proc/self/uid_map: Operation not permitted", "permission"),
            (1, "", "unshare: failed to open /proc/self/gid_map: Permission denied", "permission"),
            (1, "", "unshare: unshare failed: Function not implemented", "unsupported"),
            (77, "", "BLOCKED noexec mount permission: [Errno 1] Cannot create the private noexec fixture", "permission"),
            (77, "", "BLOCKED noexec mount unsupported: [Errno 38] Cannot create the private noexec fixture", "unsupported"),
            (126, "", "unshare: failed to execute /: Permission denied", None),
            (127, "", "unshare: failed to execute python: No such file or directory", None),
            (1, "", "unshare: failed to execute /: Permission denied", None),
            (1, "NOEXEC_MOUNT_READY", "unshare: unshare failed: Operation not permitted", None),
            (77, "NOEXEC_MOUNT_READY", "BLOCKED noexec mount permission: [Errno 1] Cannot open library", None),
        )
        for code, stdout, stderr, expected in cases:
            with self.subTest(code=code, stdout=stdout, stderr=stderr):
                self.assertEqual(namespace_failure(subprocess.CompletedProcess([], code, stdout, stderr)), expected)


if __name__ == "__main__":
    unittest.main()
