import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import published_file


class ReadOnlyPublicationTests(unittest.TestCase):
    def test_exit_zero_without_the_observed_file_identities_is_rejected(self):
        with TemporaryDirectory() as temporary:
            root = Path(temporary)
            work, sandbox = root / "work", root / "sandbox"
            work.mkdir()
            sandbox.mkdir()
            spec = {"filesystem": {"readwritePaths": [str(sandbox)], "readonlyPaths": []}, "process": {}}
            (work / "allow.json").write_text(json.dumps(spec))

            def incomplete(args, env):
                request = json.loads(args[-1].read_text())
                directories = request["filesystem"]["readonlyPaths"]
                self.assertEqual(len(directories), 1)
                self.assertTrue((Path(directories[0]) / "current.txt").is_file())
                return "EXACT_RESULT 0 accepted"

            with self.assertRaisesRegex(AssertionError, "SDK publication evidence differs"):
                published_file.read_only_boundary(None, [], {}, work, sandbox, "bubblewrap", incomplete)
            self.assertFalse(list(root.glob("mxc-publication-*")))
