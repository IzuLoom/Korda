"""Generation failures and deterministic identity are product build invariants."""

import hashlib
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("mxc_schema_generator", ROOT / "eng/generate/schema/generate.py")
GENERATOR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GENERATOR)


class GeneratorTests(unittest.TestCase):
    def test_unknown_assertion_fails_instead_of_weakening_schema(self):
        with self.assertRaisesRegex(ValueError, "Unknown assertion"):
            GENERATOR.Compiler({"type": "object", "properties": {"security": {"futureAssertion": True}}})

    def test_unknown_regex_requires_review(self):
        with self.assertRaisesRegex(ValueError, "Unreviewed regular expression"):
            GENERATOR.Compiler({"definitions": {"W365AgentsGuid": {"pattern": ".*"}}})

    def test_external_ref_fails_instead_of_fetching(self):
        compiler = GENERATOR.Compiler({"$ref": "https://example.invalid/schema"})
        with self.assertRaisesRegex(ValueError, "Unsupported reference"):
            compiler.source("test", "Test")

    def test_output_is_deterministic_and_original_bytes_are_required(self):
        upstream = Path(os.environ["MXC_UPSTREAM_SOURCE"])
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary)
            GENERATOR.generate(upstream, target / "first")
            GENERATOR.generate(upstream, target / "second")
            def hashes(root):
                return {str(path.relative_to(root)): hashlib.sha256(path.read_bytes()).hexdigest()
                        for path in root.rglob("*") if path.is_file()}
            self.assertEqual(hashes(target / "first"), hashes(target / "second"))
            manifest = json.loads((target / "first/schema-generation.json").read_text())
            self.assertEqual(785, len(manifest["coverage"]))
            bad = target / "bad/schemas/stable"
            bad.mkdir(parents=True)
            (bad / "mxc-config.schema.0.9.0-alpha.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "source hash mismatch"):
                GENERATOR.generate(target / "bad", target / "bad-output")


if __name__ == "__main__":
    unittest.main()
