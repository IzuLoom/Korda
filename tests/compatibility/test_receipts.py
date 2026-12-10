"""Check compatibility evidence across argument errors and late candidate changes."""

from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch

import check


class EvidenceTests(unittest.TestCase):
    def test_help_preserves_a_receipt_and_an_invalid_candidate_option_retires_it(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(check, "ROOT", Path(temporary)):
            receipt = check.ROOT / "target/compatibility-check/compatibility.json"
            receipt.parent.mkdir(parents=True)
            previous = '{"completeAcceptance":true}'
            receipt.write_text(previous)
            for argument, status in (("--help", 0), ("--candidate-jar", 2)):
                with (self.subTest(argument=argument), patch("sys.argv", ["check.py", argument]),
                      redirect_stderr(StringIO()), redirect_stdout(StringIO()), self.assertRaises(SystemExit) as exit_status):
                    check.main()
                self.assertEqual(exit_status.exception.code, status)
                if status:
                    self.assertFalse(receipt.exists())
                else:
                    self.assertEqual(receipt.read_text(), previous)

    def test_a_swapped_candidate_cannot_publish_a_successful_axis_or_product_result(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            jar = directory / "sdk.jar"
            jar.write_bytes(b"original")
            product = SimpleNamespace(jar=jar, sha256=check.digest(jar), pom=jar.with_suffix(".pom"), version="0.2.0")
            jar.write_bytes(b"changed after validation")
            for complete in (False, True):
                with self.subTest(complete=complete), self.assertRaisesRegex(ValueError, "SHA-256"):
                    check.publish_evidence(directory, product, 0, completeAcceptance=complete)
                self.assertFalse((directory / "compatibility.json").exists())
