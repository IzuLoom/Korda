"""Retain the release-control safety suites until their canonical migration."""

from pathlib import Path
import sys
import unittest

LEGACY = Path(__file__).resolve().parents[3] / "scripts/ci"
sys.path.insert(0, str(LEGACY))


def load_tests(loader, tests, pattern):
    suite = unittest.TestSuite()
    suite.addTests(unittest.TestLoader().discover(str(LEGACY), pattern="test_release_*.py", top_level_dir=str(LEGACY)))
    suite.addTests(unittest.TestLoader().discover(str(LEGACY), pattern="test_product_release.py", top_level_dir=str(LEGACY)))
    return suite
