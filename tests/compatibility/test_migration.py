"""An unrelated javac failure must not certify a specific API removal."""

from pathlib import Path
import tempfile
import unittest

import check


class MigrationDiagnosticsTest(unittest.TestCase):
    def test_existing_hello_class_with_a_missing_method_is_not_a_missing_type(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "HelloWorld.java"
            classes = root / "classes"
            source.write_text("package io.github.izuloom.korda.mxc; public class HelloWorld {"
                              "public static void main(String[] args) {} }")
            check.compile_java([source], str(root), classes)
            with self.assertRaisesRegex(AssertionError, "kindname.method, greeting,"):
                check.require_missing_symbol(check.ROOT / "tests/compatibility/HelloConsumer.java",
                                             str(classes), root / "negative", check.MISSING_HELLO)

    def test_classifier_on_an_unrelated_type_is_not_the_removed_runtime_accessor(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "WrongReceiver.java"
            source.write_text("class WrongReceiver { void use(String info) { info.classifier(); } }")
            with self.assertRaisesRegex(AssertionError, "kindname.variable, info, java.lang.String"):
                check.require_missing_symbol(source, str(root), root / "negative", check.MISSING_CLASSIFIER)
