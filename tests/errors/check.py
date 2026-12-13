#!/usr/bin/env python3
"""Check native error translation and bounded-heap allocation cleanup."""
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
driver = ROOT / "tests/lifetime/run_suite.py"
codes = [
    subprocess.run([sys.executable, driver, "--suite", suite], cwd=ROOT).returncode
    for suite in ("errors", "native-allocation")
]
raise SystemExit(1 if any(code not in (0, 2) for code in codes) else max(codes))
