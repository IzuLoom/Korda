#!/usr/bin/env python3
"""Verify explicit Dev permission and borrowed-client behavior on JVM and AOT."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "api"))
from support import ROOT, compile_tests, java_tool, native_suite, run, sdk
sys.path.insert(0, str(ROOT / "tests/lifetime"))
from run_suite import backend_precondition
sys.path.insert(0, str(ROOT))
from eng.build.check_task import CHECKS


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jvm-only", action="store_true", help="Run the JVM subgate; full Dev acceptance also requires Native Image")
    arguments = parser.parse_args()
    jar, classpath = sdk()
    directory = ROOT / "target/dev-check"
    sources = [*sorted((ROOT / "tests/dev").glob("*.java")), ROOT / "tests/process/BackendSupport.java",
               ROOT / "tests/lifetime/TestSupport.java"]
    classpath = compile_tests(sources, classpath, directory / "classes")
    jvm = [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-ea", "-cp", classpath, "DevSuite"]
    run(jvm)
    commands = {"jvm": jvm}
    if not arguments.jvm_only:
        image = directory / "dev-suite"
        native_suite(classpath, "DevSuite", image, native_access=True)
        commands["native-image"] = [image]
    registered = CHECKS["mxc-dev"]["backends"]
    profiles = json.loads(os.environ["MXC_CI_BACKEND_PROFILES"]) if "MXC_CI_BACKEND_PROFILES" in os.environ else registered
    hosted = os.environ.get("MXC_CI_VALIDATION_PROFILE") == "hosted-linux-integration"
    if not isinstance(profiles, list) or len(profiles) != len(set(profiles)) or set(profiles) - set(registered):
        raise ValueError("Invalid registered Dev backend selection")
    if not profiles and not hosted:
        raise ValueError("Expected at least one registered Dev backend profile")
    deferred = json.loads(os.environ["MXC_CI_DEFERRED_PROFILES"]) if hosted else {}
    if hosted and (set(profiles) & set(deferred) or set(profiles) | set(deferred) != set(registered)):
        raise ValueError("Every hosted Dev backend must have an applicable lane or a measured prerequisite")
    outcomes = {}
    for profile, reason in deferred.items():
        if not reason:
            raise ValueError("Missing hosted prerequisite observation for " + profile)
        for mode in commands:
            print(f"NOT RUN Dev {profile}/{mode}: {reason}", flush=True)
    for profile in profiles:
        reason = backend_precondition(profile)
        if reason:
            print(f"BLOCKED Dev {profile}: {reason}", flush=True)
            outcomes[profile] = 2
            continue
        for mode, command in commands.items():
            environment = dict(os.environ, MXC_TEST_BACKEND=profile)
            try:
                code = subprocess.run([*command, "--backend"], env=environment, cwd=ROOT, timeout=600).returncode
            except subprocess.TimeoutExpired:
                code = 1
            outcomes[profile + "/" + mode] = 0 if code == 0 else 1
    print(json.dumps({"candidateSha256": hashlib.sha256(jar.read_bytes()).hexdigest(), "devBackendOutcomes": outcomes,
                      "deferredHostedBackends": deferred, "mechanismAndPackagedClientModes": list(commands)},
                     sort_keys=True), flush=True)
    return 1 if 1 in outcomes.values() else 2 if 2 in outcomes.values() else 0


if __name__ == "__main__":
    raise SystemExit(main())
