#!/usr/bin/env python3
"""Verify explicit Dev permission and borrowed-client behavior on JVM and AOT."""

from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "api"))
from support import ROOT, compile_tests, java_tool, native_suite, run, sdk


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jvm-only", action="store_true", help="Run the JVM subgate; full Dev acceptance also requires Native Image")
    arguments = parser.parse_args()
    jar, classpath = sdk()
    directory = ROOT / "target/dev-check"
    classpath = compile_tests(sorted((ROOT / "tests/dev").glob("*.java")), classpath, directory / "classes")
    run([java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-ea", "-cp", classpath, "DevSuite"])
    if not arguments.jvm_only:
        native_suite(classpath, "DevSuite", directory / "dev-suite", native_access=True)
    print("Dev " + ("JVM subgate" if arguments.jvm_only else "JVM/AOT")
          + " tested product SHA-256=" + hashlib.sha256(jar.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
