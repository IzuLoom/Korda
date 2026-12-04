"""Execute the registered task-owned drivers; unavailable required gates fail closed."""

from pathlib import Path
import platform
import subprocess
import sys
import unittest

from registry import CHECKS

ROOT = Path(__file__).resolve().parents[2]


def command_for(name, root=ROOT):
    if name not in CHECKS:
        raise ValueError(f"Unknown check: {name}")
    if name == "mxc-ci":
        tests = root / "eng/ci/tests"
        if not tests.is_dir():
            raise FileNotFoundError("Required CI self-test directory is unavailable: eng/ci/tests")
        suite = unittest.TestLoader().discover(str(tests), pattern="test_*.py", top_level_dir=str(tests))
        if suite.countTestCases() == 0:
            raise FileNotFoundError("Required CI self-test suite is empty")
        return [sys.executable, "-m", "unittest", "discover", "-s", "eng/ci/tests", "-v"]
    driver = CHECKS[name]["driver"]
    if not (root / driver).is_file():
        raise FileNotFoundError(f"Required task-owned driver is unavailable: {driver}")
    return [sys.executable, driver]


def execute(name, root=ROOT):
    try:
        command = command_for(name, root)
        if platform.system() != "Linux":
            raise FileNotFoundError("The registered MXC execution host must be Linux")
        code = subprocess.run(command, cwd=root).returncode
    except FileNotFoundError as exc:
        print(f"BLOCKED {name}: {exc}", file=sys.stderr, flush=True)
        return 2
    if code:
        print(f"{'BLOCKED' if code == 2 else 'FAILED'} {name}: driver exited {code}", file=sys.stderr, flush=True)
        return 2 if code == 2 else 1
    print(f"PASSED {name}: task-owned driver completed", flush=True)
    return 0
