#!/usr/bin/env python3
"""Inspect the sole product and require the same JAR on the current host."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

from candidate_identity import verify_candidate
from inventory import inspect
from runtimes import RUNTIME_SETS, WINDOWS, host_runtime, host_runtime_set
from maven_sbom import generate

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/api"))
from support import sdk


def check_sbom(jar, pom, version):
    # Maven plugins may write relative to the POM. Keep the frozen artifact directory read-only.
    with TemporaryDirectory(prefix="korda-mxc-sbom-") as directory:
        model = Path(directory) / "pom.xml"
        shutil.copyfile(pom, model)
        verify_candidate(jar, pom=model, version=version)
        original = generate(model, destination=model.parent / "first").read_bytes()
        subject = json.loads(original)["metadata"]["component"]
        if (subject.get("group"), subject["name"], subject["version"]) != (
                "io.github.izuloom.korda", "mxc", version):
            raise AssertionError("Candidate and Maven SBOM must belong to the same effective product POM version")
        if generate(model, destination=model.parent / "second").read_bytes() != original:
            raise AssertionError("Java SBOM regeneration is not byte deterministic")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-set", choices=RUNTIME_SETS, default=host_runtime_set())
    parser.add_argument("--separate-consumers", action="store_true",
                        help="Java/Kotlin API compilation runs in its own CI job")
    args = parser.parse_args()
    subprocess.run([sys.executable, ROOT / "eng/package/test_candidate_identity.py"], cwd=ROOT, check=True)
    jar, classpath = sdk(runtime_set=args.runtime_set)
    supplied_pom = os.environ.get("MXC_CANDIDATE_POM")
    if supplied_pom is not None:
        pom = Path(supplied_pom).resolve(strict=True)
        if not pom.is_file():
            raise FileNotFoundError("Expected a candidate POM file: " + str(pom))
    else:
        pom = jar.with_suffix(".pom")
        if not pom.is_file():
            pom = ROOT / "modules/mxc/pom.xml"
    inventory = inspect(jar, pom, classpath, args.runtime_set)
    check_sbom(jar, pom, inventory["sdkVersion"])
    environment = dict(os.environ, MXC_CANDIDATE_JAR=str(jar), MXC_CANDIDATE_POM=str(pom))
    environment.setdefault("MXC_CANDIDATE_VERSION", inventory["sdkVersion"])
    environment.setdefault("MXC_CANDIDATE_SHA256", inventory["jarSha256"])
    runtime = host_runtime()
    if runtime is None:
        raise RuntimeError("Matching-host package verification requires a supported operating system and CPU")
    if not args.separate_consumers:
        options = ["--kotlin-runtime"] if runtime == WINDOWS else []
        subprocess.run([sys.executable, ROOT / "tests/consumer/check.py", *options], cwd=ROOT, env=environment, check=True)
    subprocess.run([sys.executable, ROOT / "tests/consumer/package/check.py"], cwd=ROOT, env=environment, check=True)
    directory = Path(os.environ.get("MXC_PACKAGING_HOST_EVIDENCE", ROOT / "target/package-check/hosts"))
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
