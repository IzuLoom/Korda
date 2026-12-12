#!/usr/bin/env python3
"""Verify the same assembled MXC artifacts ran on every release host."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "eng/ci"), str(ROOT / "eng/native")]
from check_release_pom import materialize
from evidence import check_host, require, validate_native_evidence, validate_sbom
from product_release import artifacts, candidate_digest, sha256
from products import GROUP, STABLE_VERSION
from runtimes import RUNTIME_SETS, library_name
from source import PINS

RUNTIMES = RUNTIME_SETS["all"]
NATIVE_PREFIX = "META-INF/korda-mxc/"

spec = importlib.util.spec_from_file_location("mxc_runtime_trust", ROOT / "eng/generate/runtime/generate.py")
runtime_trust = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime_trust)


def read_json(path):
    return runtime_trust.strict_json(path.read_bytes())


def require_files(directory, expected):
    require(directory.is_dir() and not directory.is_symlink(), "Expected directory: " + str(directory))
    actual = set()
    for path in directory.rglob("*"):
        require(not path.is_symlink() and (path.is_file() or path.is_dir()),
                "Symbolic link or special file in release evidence: " + str(path))
        if path.is_file():
            actual.add(path.relative_to(directory).as_posix())
    require(actual == set(expected), f"Unexpected file inventory in {directory}: {sorted(actual ^ set(expected))}")


def source_identity(checkout, commit, version):
    require(re.fullmatch(r"[0-9a-f]{40}", commit), "Expected an immutable source commit SHA")
    require(re.fullmatch(STABLE_VERSION, version) and version != "0.1.0", "Expected an MXC SDK release version")

    def git(*args):
        return subprocess.check_output(["git", *args], cwd=checkout)

    require(git("rev-parse", "--verify", "HEAD").decode().strip() == commit,
            "Release source checkout differs from the requested commit")
    epoch = int(git("show", "-s", "--format=%ct", commit, "--"))
    pom = materialize(git("show", commit + ":modules/mxc/pom.xml"), "mxc", ["mxc"], version)
    return epoch, pom


def checked_artifacts(candidate, version, expected_pom, assembly):
    files = artifacts(["mxc"], version)
    require_files(candidate, [path.as_posix() for path in files])
    digest = candidate_digest(candidate, files)
    records = {path.as_posix(): {"sha256": sha256(candidate / path), "bytes": (candidate / path).stat().st_size}
               for path in files}
    require(records == assembly["files"], "Maven artifact bytes differ from assembly")
    jar = next(candidate / path for path in files if path.name == f"mxc-{version}.jar")
    require(jar.with_suffix(".pom").read_bytes() == expected_pom,
            "Maven POM differs from the version-stamped source commit")
    require(assembly["mainJarSha256"] == sha256(jar), "Assembly main JAR SHA-256 differs from the candidate")
    return files, jar, {name: record["sha256"] for name, record in records.items()}, digest


def archive_files(archive):
    entries = archive.infolist()
    names = [entry.filename for entry in entries]
    require(len(names) == len(set(names)), "Duplicate ZIP entries in the release JAR")
    for entry in entries:
        name = entry.filename.rstrip("/")
        parts = PurePosixPath(name).parts
        require(parts and not name.startswith("/") and all(part != ".." for part in parts)
                and name == str(PurePosixPath(name)) and "\\" not in name
                and not stat.S_ISLNK(entry.external_attr >> 16),
                "Unsafe ZIP entry in the release JAR: " + entry.filename)
    return {entry.filename for entry in entries if not entry.is_dir()}


def verify_jar(jar, version, runtime_evidence):
    require(set(runtime_evidence) == set(RUNTIMES), "Assembly does not contain the three supported runtimes")
    fingerprint = runtime_trust.ABI_FINGERPRINT
    embedded = {}
    runtime_sizes = {}
    expected_manifests = {}
    expected_names = {NATIVE_PREFIX + "expected-runtimes.json"}
    with zipfile.ZipFile(jar) as archive:
        names = archive_files(archive)
        for runtime in RUNTIMES:
            prefix = NATIVE_PREFIX + runtime + "/"
            raw = archive.read(prefix + "runtime.json")
            manifest = runtime_trust.validate_manifest(raw, runtime, version, fingerprint)
            manifest_hash = hashlib.sha256(raw).hexdigest()
            content = {"runtime.json": manifest_hash}
            for entry in manifest["files"]:
                with archive.open(prefix + entry["path"]) as stream:
                    digest = hashlib.file_digest(stream, "sha256").hexdigest()
                require(digest == entry["sha256"], "Embedded runtime file changed: " + prefix + entry["path"])
                content[entry["path"]] = digest
            expected_names.update(prefix + name for name in content)
            runtime_sizes[runtime] = sum(archive.getinfo(prefix + name).file_size for name in content)
            relative = "native/" + library_name(runtime)
            identity = {"manifestSha256": manifest_hash, "nativeSha256": content[relative],
                        "targetTriple": manifest["targetTriple"]}
            require(all(runtime_evidence[runtime][key] == value for key, value in identity.items()),
                    "Runtime in the JAR differs from native assembly evidence: " + runtime)
            embedded[runtime] = content
            expected_manifests[runtime] = {"manifestSha256": manifest_hash}
        native_names = {name for name in names if name.startswith(NATIVE_PREFIX)
                        or name.lower().endswith((".so", ".dylib", ".dll"))}
        require(native_names == expected_names, "Extra or missing native files in the release JAR")
        audit = runtime_trust.strict_json(archive.read(NATIVE_PREFIX + "expected-runtimes.json"))
        require(audit == {"schemaVersion": 1, "sdkVersion": version, "nativeVersion": PINS["nativeVersion"],
                          "upstreamCommit": PINS["upstreamCommit"], "abiManifestSha256": fingerprint,
                          "runtimes": expected_manifests}, "Expected runtime inventory differs from the embedded manifests")
        resources = sum(name.startswith((NATIVE_PREFIX, "META-INF/licenses/"))
                        or name in {"META-INF/LICENSE", "META-INF/NOTICE"} for name in names)
    for suffix in ("-sources.jar", "-javadoc.jar"):
        with zipfile.ZipFile(jar.with_name(jar.stem + suffix)) as archive:
            require(not any(name.startswith((NATIVE_PREFIX, "META-INF/native-image/"))
                            or name.lower().endswith((".so", ".dylib", ".dll")) for name in archive_files(archive)),
                    "Native resources are only allowed in the main JAR: " + suffix)
    return embedded, resources, runtime_sizes


def read_hashed_json(path, digest):
    data = path.read_bytes()
    require(hashlib.sha256(data).hexdigest() == digest, "Release evidence changed: " + path.name)
    return runtime_trust.strict_json(data)


def verify_native(evidence, runtime, record, inventory, commit, epoch, version):
    prefix = "native-" + runtime
    provenance = read_hashed_json(evidence / (prefix + ".provenance.json"), record["provenanceSha256"])
    metadata = read_hashed_json(evidence / (prefix + ".metadata.json"), record["metadataSha256"])
    bom = read_hashed_json(evidence / (prefix + ".cdx.json"), record["sbomSha256"])
    validate_native_evidence(runtime, version=version, commit=commit, epoch=epoch, record=record,
                             inventory=inventory, provenance=provenance, metadata=metadata, bom=bom)


def verify_consumer(report, runtime, version, main_hash, files, record, resources, runtime_sizes):
    check_host(runtime, report["host"]["system"], report["host"]["cpu"])
    manifest_hash, native_hash = record["manifestSha256"], record["nativeSha256"]
    relative = "native/" + library_name(runtime)
    native = {"runtimeId": runtime, "relativePath": relative, "librarySha256": native_hash}
    require(all(report[key] == value for key, value in {"package": GROUP + ":mxc", "artifacts": files,
                "candidateVersion": version, "candidateSha256": main_hash, "runtimeId": runtime,
                "evidenceLevel": "matching_cpu_consumer_executed", "runtimeManifestSha256": manifest_hash,
                "nativeRelativePath": relative, "nativeSha256": native_hash}.items())
            and report["emptyMavenRepository"] is True, "Maven consumer used different artifacts: " + runtime)
    executions = report["executions"]
    require(len(executions) == 2 and {row["mode"] for row in executions} == {"classpath", "JPMS"}
            and all(row["coldAndWarm"] is True and all(row[key] == value for key, value in native.items())
                    for row in executions), "JVM classpath or JPMS did not load the installed runtime: " + runtime)
    kotlin = report["kotlinExecution"]
    require(kotlin["coldAndWarm"] is True and all(kotlin[key] == value for key, value in native.items())
            and kotlin["mode"] == "classpath", "Kotlin did not load the installed runtime: " + runtime)
    aot = report["nativeImageEvidence"]
    require(set(report["nativeImageModes"]) == {"classpath", "JPMS"}
            and set(report["nativeImageRuntimeByMode"]) == {"classpath", "jpms"}
            and report["nativeImageRuntimeByMode"] == aot["loadedRuntimeByMode"]
            and all(all(row[key] == value for key, value in native.items())
                    for row in aot["loadedRuntimeByMode"].values())
            and aot["jarSha256"] == main_hash and aot["resourcesPerMode"] == resources
            and aot["resourceBytesByRuntime"] == runtime_sizes
            and set(aot["executableBytes"]) == {"classpath", "jpms"}
            and all(type(size) is int and size > 0 for size in aot["executableBytes"].values())
            and aot["classpath"] == aot["jpms"] == "real-sdk-passed"
            and aot["executedMxcDescriptorFamilies"] == 15
            and aot["missingNamedRegistration"] == "compiled-then-runtime-lookup-failed",
            "Native Image classpath or JPMS evidence differs from the aggregate JAR: " + runtime)


def verify(directory, commit, version, checkout, expected_digest=None):
    epoch, expected_pom = source_identity(checkout, commit, version)
    require({path.name for path in directory.iterdir()} == {"candidate", "evidence", "consumers"},
            "Expected only the Maven artifacts, assembly evidence and consumer receipts")
    candidate, evidence, consumers = (directory / name for name in ("candidate", "evidence", "consumers"))
    require_files(evidence, {"assembly.json", "maven-product.cdx.json"}
                  | {f"native-{runtime}.{extension}" for runtime in RUNTIMES
                     for extension in ("cdx.json", "metadata.json", "provenance.json")})
    require_files(consumers, {runtime + ".json" for runtime in RUNTIMES})
    assembly = read_json(evidence / "assembly.json")
    require((assembly["schemaVersion"], assembly["sourceCommit"], assembly["candidateVersion"]) == (1, commit, version),
            "Assembled release differs from the requested Git commit or version")
    files, jar, hashes, digest = checked_artifacts(candidate, version, expected_pom, assembly)
    embedded, resources, runtime_sizes = verify_jar(jar, version, assembly["runtimes"])
    maven_bom = read_hashed_json(evidence / "maven-product.cdx.json", assembly["mavenSbomSha256"])
    validate_sbom(maven_bom, epoch, {"group": GROUP, "name": "mxc", "version": version}, "Maven product")
    for runtime in RUNTIMES:
        record = assembly["runtimes"][runtime]
        verify_native(evidence, runtime, record, embedded[runtime], commit, epoch, version)
        verify_consumer(read_json(consumers / (runtime + ".json")), runtime, version, assembly["mainJarSha256"],
                        hashes, record, resources, runtime_sizes)
    require(candidate_digest(candidate, files) == digest, "Maven artifacts changed during verification")
    require(expected_digest is None or digest == expected_digest,
            "Maven artifacts differ from the verified release candidate")
    return digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--expected-digest")
    args = parser.parse_args()
    try:
        digest = verify(args.input, args.commit, args.version, Path.cwd(), args.expected_digest)
        if output := os.environ.get("GITHUB_OUTPUT"):
            with Path(output).open("a", encoding="utf-8") as stream:
                stream.write(f"candidate_digest={digest}\n")
        print(f"Verified Maven artifacts on {', '.join(RUNTIMES)}. Candidate SHA-256 {digest}")
    except (AssertionError, KeyError, OSError, RuntimeError, TypeError, ValueError,
            subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"Cannot verify the MXC release candidate: {exc}\n")


if __name__ == "__main__":
    main()
