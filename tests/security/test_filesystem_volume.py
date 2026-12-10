import errno
import hashlib
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest

import filesystem_volume


class FilesystemVolumeTests(unittest.TestCase):
    def test_writable_and_readonly_mounts_are_distinguished(self):
        for readonly in (False, True):
            with self.subTest(readonly=readonly):
                valid = {"mountpoint": True, "readonly": readonly, "writeErrno": errno.EROFS if readonly else 0}
                filesystem_volume.validate_observation(valid, readonly, "bubblewrap")
                with self.assertRaises(AssertionError):
                    filesystem_volume.validate_observation(valid, not readonly, "bubblewrap")
                with self.assertRaises(AssertionError):
                    filesystem_volume.validate_observation(dict(valid, mountpoint=False), readonly, "bubblewrap")

    def test_denied_write_requires_a_readonly_mount_on_lxc(self):
        for error in (0, errno.EACCES, errno.EPERM, errno.ENOENT, errno.ETIMEDOUT):
            with self.subTest(error=error), self.assertRaises(AssertionError):
                filesystem_volume.validate_observation({"mountpoint": True, "readonly": True, "writeErrno": error},
                                                       True, "lxc-unprivileged")

    def test_each_caller_must_persist_its_own_write(self):
        observation = {"mountpoint": True, "readonly": False, "writeErrno": 0}
        line = json.dumps(observation, sort_keys=True)
        raw = (line + "\n").encode()
        digest = hashlib.sha256(raw).hexdigest()
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            marker = work / "document"
            for missing_writer in ("sdk", "native", None):
                with self.subTest(missing_writer=missing_writer):
                    def sdk(args, env):
                        self.assertEqual(json.loads(args[-1].read_text()), {"control": True})
                        if missing_writer != "sdk":
                            marker.write_bytes(filesystem_volume.UPDATED)
                        return f"EXACT_STDOUT {len(raw)} {digest}\nEXACT_RESULT 0 {line}"

                    def native(wire, *, retain):
                        self.assertEqual(json.loads(wire), {"control": True})
                        self.assertFalse(retain)
                        self.assertEqual(marker.read_bytes(), filesystem_volume.INITIAL)
                        if missing_writer != "native":
                            marker.write_bytes(filesystem_volume.UPDATED)
                        return {"status": 0, "exitCode": 0, "timedOut": False, "stdoutBytes": len(raw),
                                "stdoutSha256": digest, "stderrBytes": 0}

                    inputs = (SimpleNamespace(run=native), [], {}, work, sdk, "case", {"control": True},
                              marker, False, "bubblewrap")
                    if missing_writer:
                        with self.assertRaisesRegex(AssertionError, "SDK" if missing_writer == "sdk" else "Pinned C"):
                            filesystem_volume.observation(*inputs)
                    else:
                        result = filesystem_volume.observation(*inputs)
                        self.assertEqual(result["observation"], observation)


if __name__ == "__main__":
    unittest.main()
