#!/usr/bin/env python3
"""Inspect the sole product and require the same JAR on the current Linux host."""

from __future__ import annotations

import json
import os
from pathlib import Path
import platform
import subprocess
import sys

from inventory import inspect
from maven_sbom import generate

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/api"))
from support import sdk


def main():
    subprocess.run([sys.executable, ROOT / "eng/package/test_candidate_identity.py"], cwd=ROOT, check=True)
    jar, classpath = sdk()
    supplied_pom = os.environ.get("MXC_CANDIDATE_POM")
    if supplied_pom is not None:
        pom = Path(supplied_pom).resolve(strict=True)
        if not pom.is_file():
            raise FileNotFoundError("Expected a candidate POM file: " + str(pom))
    else:
        pom = jar.with_suffix(".pom")
        if not pom.is_file():
            pom = ROOT / "modules/mxc/pom.xml"
    inventory = inspect(jar, pom, classpath)
    first = generate()
    subject = json.loads(first.read_text())["metadata"]["component"]
    if (subject.get("group"), subject["name"], subject["version"]) != (
            "io.github.izuloom.korda", "mxc", inventory["sdkVersion"]):
        raise AssertionError("Candidate and Maven SBOM must belong to the same effective product POM version")
    original = first.read_bytes()
    if generate().read_bytes() != original:
        raise AssertionError("Java SBOM regeneration is not byte deterministic")
    environment = dict(os.environ, MXC_CANDIDATE_JAR=str(jar), MXC_CANDIDATE_POM=str(pom))
    environment.setdefault("MXC_CANDIDATE_VERSION", inventory["sdkVersion"])
    environment.setdefault("MXC_CANDIDATE_SHA256", inventory["jarSha256"])
    subprocess.run([sys.executable, ROOT / "tests/consumer/check.py"], cwd=ROOT, env=environment, check=True)
    subprocess.run([sys.executable, ROOT / "tests/consumer/package/check.py"], cwd=ROOT, env=environment, check=True)
    directory = Path(os.environ.get("MXC_PACKAGING_HOST_EVIDENCE", ROOT / "target/package-check/hosts"))
    cpu = platform.machine().lower()
    runtime = "linux-" + {"amd64": "x86_64", "arm64": "aarch64"}.get(cpu, cpu)
    receipt = directory / (runtime + ".json")
    if not receipt.is_file():
        print("BLOCKED packaging: missing local consumer evidence for " + runtime, file=sys.stderr)
        return 2
    value = json.loads(receipt.read_text())
    if value.get("runtimeId") != runtime or value.get("candidateSha256") != inventory["jarSha256"]:
        raise AssertionError("The host consumed a different runtime or different main JAR")
    if value.get("evidenceLevel") != "matching_cpu_consumer_executed" or value.get("nativeImageModes") != ["classpath", "JPMS"]:
        raise AssertionError("Missing local JVM/Native Image consumption evidence")
    print("Single product main/source/Javadoc/POM/notices/SBOM and host consumers passed: " + inventory["jarSha256"])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
