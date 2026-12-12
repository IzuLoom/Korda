#!/usr/bin/env python3
"""Build and retain one verified native release artifact on its matching host."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/ci"))
from check_release_pom import check as check_pom
from products import STABLE_VERSION, unique_keys

sys.path.insert(0, str(ROOT / "eng/native"))
from build import verify_runtime
from reproducible import inventory
from runtimes import LINUX, MACOS, WINDOWS, RUNTIME_SETS, host_runtime
from sbom import validate_graph
from source import PINS, command, effective_version, sha256, source_root, verify_source

from evidence import validate_native_evidence

SIDECARS = ("cdx.json", "provenance.json", "metadata.json")


def release_checkout(version):
    if not re.fullmatch(STABLE_VERSION, version):
        raise ValueError("Expected a stable MAJOR.MINOR.PATCH version")
    check_pom(ET.parse(ROOT / "modules/mxc/pom.xml").getroot(), "mxc", version)
    if effective_version() != version:
        raise ValueError("Effective Maven SDK version differs from the requested release version")
    commit = command(["git", "rev-parse", "HEAD"], cwd=ROOT).strip()
    epoch = int(command(["git", "show", "-s", "--format=%ct", commit], cwd=ROOT).strip())
    return commit, epoch


def sidecars(runtime):
    return tuple(f"native-{runtime}.{suffix}" for suffix in SIDECARS)


def read_json(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected a regular release evidence file: " + str(path))
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_keys)


def verify_native(directory, runtime, version, commit, epoch, source, source_identity):
    """Validate the complete transferred runtime and its producer observations."""
    payload = directory / runtime
    evidence = directory / "evidence"
    if payload.is_symlink() or evidence.is_symlink():
        raise ValueError("Native inputs must be real directories")
    manifest = read_json(payload / "runtime.json")
    binary = verify_runtime(payload, runtime)
    if manifest["sdkVersion"] != version:
        raise ValueError("Runtime SDK version differs from the release stamp: " + runtime)

    sbom_path, provenance_path, metadata_path = (evidence / name for name in sidecars(runtime))
    provenance, metadata, sbom = map(read_json, (provenance_path, metadata_path, sbom_path))
    target = PINS["targets"][runtime]
    if (any(provenance.get(field) != value or provenance["sbom"].get(field) != value
            for field, value in source_identity.items())
            or provenance[{LINUX: "elf", MACOS: "machO", WINDOWS: "pe"}[runtime]] != binary):
        raise ValueError("Native producer and SBOM source or measured binary differs from the release inputs: " + runtime)
    record = {"manifestSha256": sha256(payload / "runtime.json"), "nativeSha256": binary["sha256"],
              "targetTriple": target, "sbomSha256": sha256(sbom_path),
              "provenanceSha256": sha256(provenance_path), "metadataSha256": sha256(metadata_path)}
    validate_native_evidence(runtime, version=version, commit=commit, epoch=epoch, record=record,
                             inventory=inventory(payload), provenance=provenance, metadata=metadata, bom=sbom)
    validate_graph(sbom, metadata, source, target)
    return record


def produce(runtime, version, output):
    if host_runtime() != runtime:
        raise ValueError(f"Native release production for {runtime} requires a matching host, observed {platform.system()} {platform.machine()}")
    commit, epoch = release_checkout(version)
    if output.exists():
        raise ValueError("Native release output must be new: " + str(output))
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="native-", dir=output.parent) as temporary:
        staged = Path(temporary) / "output"
        environment = {**os.environ, "MXC_CI_MACHINE": runtime, "MXC_NATIVE_OUTPUT_ROOT": str(staged),
                       "SOURCE_DATE_EPOCH": str(epoch)}
        subprocess.run([sys.executable, ROOT / "eng/native/check.py"], cwd=ROOT, env=environment, check=True)
        originals = (ROOT / "target/release/sbom" / sidecars(runtime)[0],
                     ROOT / "target/native" / runtime / "provenance.json",
                     ROOT / "target/native" / runtime / "production-metadata.json")
        evidence = staged / "evidence"
        evidence.mkdir()
        for original, name in zip(originals, sidecars(runtime), strict=True):
            shutil.copyfile(original, evidence / name)
        source = source_root()
        result = verify_native(staged, runtime, version, commit, epoch, source, verify_source(source))
        staged.rename(output)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", required=True, choices=RUNTIME_SETS["all"])
    parser.add_argument("--version", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(produce(args.runtime, args.version, args.output.resolve()), sort_keys=True))


if __name__ == "__main__":
    main()
