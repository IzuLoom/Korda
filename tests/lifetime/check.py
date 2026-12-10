#!/usr/bin/env python3
"""Execute the complete task-owned JVM/native verification lane."""
import subprocess
import sys
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
command = [sys.executable, str(ROOT / "tests/lifetime/run_suite.py"), "--suite", 'ownership']
codes = [subprocess.run(command, cwd=ROOT).returncode]
codes.append(subprocess.run([*command, "--native-image"], cwd=ROOT).returncode)
raise SystemExit(1 if any(code not in (0, 2) for code in codes) else 2 if 2 in codes else 0)
