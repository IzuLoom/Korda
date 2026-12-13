#!/usr/bin/env python3
"""Assemble one versioned Maven product from all three verified native builds."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

from produce import ROOT, release_checkout, sidecars, verify_native
from product_release import GROUP_PATH, artifacts, collect
from reproducible import inventory
from runtimes import LINUX, RUNTIME_SETS, host_runtime, library_name
from source import sha256, source_root, verify_source


def assemble(version, inputs, output):
    if host_runtime() != LINUX:
        raise ValueError("Release assembly requires the Linux x64 host with GNU ELF inspection tools")
    commit, epoch = release_checkout(version)
    if output.exists():
        raise ValueError("Release assembly output must be new: " + str(output))
    output.parent.mkdir(parents=True, exist_ok=True)
    source = source_root()
    source_identity = verify_source(source)
    runtimes = RUNTIME_SETS["all"]
    expected_names = {"evidence", *runtimes}
    initial_native = inventory(inputs)
    if ({path.name for path in inputs.iterdir()} != expected_names
            or {path.name for path in (inputs / "evidence").iterdir()} != {name for runtime in runtimes for name in sidecars(runtime)}):
        raise ValueError("Native release inputs must contain exactly three runtime trees and their evidence")
    records = {runtime: verify_native(inputs, runtime, version, commit, epoch, source, source_identity)
               for runtime in runtimes}
    build_env = {**os.environ, "SOURCE_DATE_EPOCH": str(epoch)}
    subprocess.run([sys.executable, ROOT / "eng/package/build.py", "--runtime-set", "all",
                    "--native-root", inputs], cwd=ROOT, env=build_env, check=True)

    with tempfile.TemporaryDirectory(prefix="assembly-", dir=output.parent) as temporary:
        staged = Path(temporary) / "output"
        candidate = staged / "candidate"
        files = {path: ROOT / local for path, local in artifacts(["mxc"], version).items()}
        collect(files, candidate)
        files = {path.as_posix(): {"sha256": sha256(candidate / path), "bytes": (candidate / path).stat().st_size}
                 for path in files}
        directory = candidate / GROUP_PATH / "mxc" / version
        jar, pom = (directory / f"mxc-{version}.{suffix}" for suffix in ("jar", "pom"))
        jar_digest = sha256(jar)
        build_env.update(MXC_CANDIDATE_JAR=str(jar), MXC_CANDIDATE_POM=str(pom),
                         MXC_CANDIDATE_SHA256=jar_digest, MXC_CANDIDATE_VERSION=version)
        subprocess.run([sys.executable, ROOT / "eng/package/inventory.py", "--runtime-set", "all",
                        "--jar", jar, "--pom", pom], cwd=ROOT, env=build_env, check=True)
        with zipfile.ZipFile(jar) as archive:
            for runtime in runtimes:
                prefix = f"META-INF/korda-mxc/{runtime}/"
                for name in ("runtime.json", f"native/{library_name(runtime)}"):
                    if archive.read(prefix + name) != (inputs / runtime / name).read_bytes():
                        raise ValueError("Assembly changed the verified native resource: " + prefix + name)

        evidence = staged / "evidence"
        shutil.copytree(inputs / "evidence", evidence)
        if inventory(inputs) != initial_native:
            raise ValueError("Native inputs changed during candidate assembly")
        if any(sha256(evidence / name) != initial_native["evidence/" + name]
               for runtime in records for name in sidecars(runtime)):
            raise ValueError("Native producer evidence changed during copying")
        subprocess.run([sys.executable, ROOT / "eng/package/maven_sbom.py"], cwd=ROOT, env=build_env, check=True)
        bom = ROOT / "target/release/sbom/maven-product.cdx.json"
        shutil.copyfile(bom, evidence / bom.name)
        if inventory(candidate) != {path: record["sha256"] for path, record in files.items()}:
            raise ValueError("Maven product files changed after inspection")
        receipt = {"schemaVersion": 1, "sourceCommit": commit, "candidateVersion": version,
                   "mainJarSha256": jar_digest, "files": files, "runtimes": records,
                   "mavenSbomSha256": sha256(evidence / bom.name)}
        (evidence / "assembly.json").write_text(json.dumps(receipt, sort_keys=True, indent=2) + "\n", encoding="utf-8")
        staged.rename(output)
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--inputs", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(assemble(args.version, args.inputs.resolve(strict=True), args.output.resolve()), sort_keys=True))


if __name__ == "__main__":
    main()
