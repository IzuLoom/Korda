"""Failures that must not be normalized away by a compatibility fingerprint."""

import importlib.util
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("compatibility_baseline", ROOT / "eng/compatibility/baseline.py")
BASELINE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BASELINE)


class BaselineTests(unittest.TestCase):
    def test_strict_json_rejects_duplicates_and_non_json_numbers(self):
        for text in ['{"x":1,"x":2}', '{"x":NaN}', '{"x":Infinity}']:
            with self.assertRaises(ValueError):
                BASELINE.read_json(text)

    def test_runtime_trust_includes_whitespace_but_abi_identity_does_not(self):
        first, second = b'{"value":1}', b'{ "value": 1 }\n'
        self.assertNotEqual(BASELINE.sha256(first), BASELINE.sha256(second))
        self.assertEqual(BASELINE.canonical(BASELINE.read_json(first)), BASELINE.canonical(BASELINE.read_json(second)))

    def test_complete_manifest_annotation_is_identity(self):
        self.assertNotEqual(BASELINE.sha256(BASELINE.canonical({"abi": 1, "annotation": "a"})),
                            BASELINE.sha256(BASELINE.canonical({"abi": 1, "annotation": "b"})))

    def test_every_source_row_has_an_explicit_disposition(self):
        BASELINE.read_baseline()


if __name__ == "__main__":
    unittest.main()
