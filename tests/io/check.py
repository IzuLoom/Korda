#!/usr/bin/env python3
"""Verify stream behavior and descriptor cleanup after native-transfer allocation failure."""
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
driver = ROOT / "tests/lifetime/run_suite.py"
codes = []
for mode in ([], ["--native-image"]):
    for suite in ("io-allocation-failure", "streams"):
        result = subprocess.run([sys.executable, driver, "--suite", suite, *mode], cwd=ROOT)
        codes.append(result.returncode)
raise SystemExit(1 if any(code not in (0, 2) for code in codes) else max(codes))
