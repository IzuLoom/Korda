#!/usr/bin/env python3
"""Build a disposable candidate and rehearse Central assembly with upload disabled.

This command produces assembly evidence only. It never signs, publishes, tags,
changes a development POM, or approves an incomplete product acceptance matrix.
"""

from __future__ import annotations

import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/ci"))
from check_release_pom import check as check_pom, materialize
from product_release import SUFFIXES, artifacts, collect, sha256
from products import MAVEN, STABLE_VERSION, load_products

CHECKSUMS = {".md5": "md5", ".sha1": "sha1", ".sha256": "sha256", ".sha512": "sha512"}


@contextmanager
def working_directory(directory):
    original = Path.cwd()
    os.chdir(directory)
    try:
        yield
    finally:
        os.chdir(original)


def run(command, *, cwd=ROOT, environment=None):
    print("+ " + shlex.join(map(str, command)), flush=True)
    return subprocess.run(list(map(str, command)), cwd=cwd, env=environment, check=True)


def git(*arguments):
    return subprocess.check_output(["git", *arguments], cwd=ROOT, text=True).strip()


def validate_unsigned_bundle(bundle, repository, files):
    """Require exactly four unchanged product files and all standard checksums."""
    expected = {path.as_posix() + suffix for path in files for suffix in ("", *CHECKSUMS)}
    with zipfile.ZipFile(bundle) as archive:
        actual = [item.filename for item in archive.infolist() if not item.is_dir()]
        if len(actual) != len(set(actual)) or set(actual) != expected:
            raise ValueError("Unsigned local bundle contains missing, duplicate or extra product artifacts")
        for path in files:
            data = (repository / path).read_bytes()
            if archive.read(path.as_posix()) != data:
                raise ValueError("Central assembly changed an already audited artifact: " + path.as_posix())
            for suffix, algorithm in CHECKSUMS.items():
                if archive.read(path.as_posix() + suffix).decode("ascii").strip() != hashlib.new(algorithm, data).hexdigest():
                    raise ValueError("Bundle checksum does not describe the fixed artifact: " + path.as_posix() + suffix)


def bundle_negatives(bundle, repository, files, directory):
    """Exercise mutations of the actual produced bundle, never substitute fixtures."""
    with zipfile.ZipFile(bundle) as original:
        entries = {item.filename: original.read(item.filename) for item in original.infolist() if not item.is_dir()}
    jar = next(path.as_posix() for path in files if path.name.endswith(".jar") and not path.name.endswith(("-sources.jar", "-javadoc.jar")))
    changes = {
        "missing-attachment": {name: data for name, data in entries.items() if not name.endswith("-sources.jar")},
        "extra-product": {**entries, "io/github/izuloom/korda/mxc-dev/0.2.0/mxc-dev-0.2.0.jar": b"forbidden"},
        "changed-main": {**entries, jar: entries[jar] + b"changed"},
        "stale-checksum": {**entries, jar + ".sha256": b"0" * 64},
    }
    for case, content in changes.items():
        mutated = directory / (case + ".zip")
        with zipfile.ZipFile(mutated, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, data in content.items():
                archive.writestr(name, data)
        try:
            validate_unsigned_bundle(mutated, repository, files)
        except ValueError:
            continue
        raise AssertionError("Local bundle accepted a real inventory mutation: " + case)
    # The canonical signed-bundle verifier must reject this genuinely unsigned set.
    from product_release import validate_bundle
    try:
        validate_bundle(bundle, repository, files)
    except ValueError:
        return len(changes) + 1
    raise AssertionError("Unsigned assembly was incorrectly accepted as a signed release")


def native_environment(environment, runtime):
    result = dict(environment)
    overrides = json.loads(os.environ.get("MXC_RELEASE_NATIVE_ENV", "{}"))
    if not isinstance(overrides, dict) or set(overrides) - {"linux-x86_64", "linux-aarch64"}:
        raise ValueError("Native environment overrides must identify the two fixed runtime targets")
    values = overrides.get(runtime, {})
    allowed = {"PKG_CONFIG_ALLOW_CROSS", "PKG_CONFIG_SYSROOT_DIR", "PKG_CONFIG_LIBDIR",
               "CC_x86_64_unknown_linux_gnu", "CC_aarch64_unknown_linux_gnu",
               "CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_LINKER", "CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER"}
    if not isinstance(values, dict) or set(values) - allowed or any(not isinstance(value, str) for value in values.values()):
        raise ValueError("Only reviewed target compiler/pkg-config locations can be supplied for native construction")
    result.update(values)
    return result


def prepare_checkout(source, version, output):
    if not re.fullmatch(STABLE_VERSION, version) or version == "0.1.0":
        raise ValueError("Choose a new stable candidate; the immutable Hello release cannot be restamped")
    commit = git("rev-parse", "--verify", source + "^{commit}")
    if output is None:
        directory = ROOT / "target/release/rehearsals"
        directory.mkdir(parents=True, exist_ok=True)
        output = Path(tempfile.mkdtemp(prefix=commit + "-" + version + "-", dir=directory))
    else:
        output = output.resolve()
        if output == ROOT or output in ROOT.parents:
            raise ValueError("A rehearsal must use its own disposable directory")
        output.mkdir(parents=True, exist_ok=True)
        if any(output.iterdir()):
            raise ValueError("Choose an empty --output directory for a fresh rehearsal. Previous files are preserved.")
    checkout = output / "checkout"
    marker = output / "candidate-inputs.json"
    identity = {"sourceCommit": commit, "candidateVersion": version,
                "sourceDateEpoch": int(git("show", "-s", "--format=%ct", commit))}
    original_pom = subprocess.check_output(["git", "show", commit + ":modules/mxc/pom.xml"], cwd=ROOT)
    expected_pom = materialize(original_pom, "mxc", ["mxc"], version)
    run(["git", "worktree", "add", "--detach", checkout, commit])
    model = ET.parse(checkout / "modules/mxc/pom.xml").getroot()
    if model.findtext(MAVEN + "version") != "0-SNAPSHOT":
        raise ValueError("Candidate construction must begin with committed development POMs")
    run([checkout / "scripts/ci/set-release-version.sh", "mxc", version], cwd=checkout)
    marker.write_text(json.dumps(identity, sort_keys=True, indent=2) + "\n")
    check_pom(ET.parse(checkout / "modules/mxc/pom.xml").getroot(), "mxc", version)
    if (checkout / "modules/mxc/pom.xml").read_bytes() != expected_pom:
        raise ValueError("Disposable POM differs from the canonical version-only transformation of the reviewed source")
    return checkout, identity


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--commit", default="HEAD")
    parser.add_argument("--version", required=True)
    parser.add_argument("--output", type=Path, help="Empty output directory; otherwise allocate a fresh rehearsal directory")
    parser.add_argument("--x86-64-target-dir", type=Path)
    parser.add_argument("--aarch64-target-dir", type=Path)
    parser.add_argument("--consumer", action="store_true", help="Execute cold-repository classpath/JPMS JVM/AOT consumers after assembly")
    arguments = parser.parse_args()
    try:
        source_value = os.environ.get("MXC_SOURCE_DIR") or os.environ.get("MXC_UPSTREAM_SOURCE")
        tool_value = os.environ.get("MXC_CYCLONEDX_SOURCE")
        if not source_value or not Path(source_value).is_dir() or not tool_value or not Path(tool_value).is_dir():
            print("BLOCKED local rehearsal: pinned MXC and cargo-cyclonedx source directories are required", file=sys.stderr)
            return 2
        source = Path(source_value).resolve()
        checkout, identity = prepare_checkout(arguments.commit, arguments.version, arguments.output)
        output = checkout.parent
        environment = dict(os.environ, SOURCE_DATE_EPOCH=str(identity["sourceDateEpoch"]))
        # No signing or publication identity is consumed by this assembly command.
        for key in ("CENTRAL_USERNAME", "CENTRAL_PASSWORD", "MAVEN_GPG_KEY", "MAVEN_GPG_KEY_FINGERPRINT", "MAVEN_GPG_PASSPHRASE"):
            environment.pop(key, None)
        for key in list(environment):
            if key.startswith("MXC_CANDIDATE_"):
                environment.pop(key)
        environment["MXC_SOURCE_DIR"] = str(source)
        environment["MXC_CYCLONEDX_SOURCE"] = str(Path(tool_value).resolve())
        native_root = checkout / "modules/mxc/target/native-runtime"
        environment["MXC_NATIVE_ROOT"] = str(native_root)
        for runtime, target in (("linux-x86_64", arguments.x86_64_target_dir), ("linux-aarch64", arguments.aarch64_target_dir)):
            command = [sys.executable, checkout / "eng/native/build.py", "--source", source,
                       "--runtime-id", runtime, "--output-root", native_root]
            if target:
                command.extend(["--target-dir", target.resolve()])
            run(command, cwd=checkout, environment=native_environment(environment, runtime))
        run([sys.executable, checkout / "eng/package/build.py"], cwd=checkout, environment=environment)
        with working_directory(checkout):
            packages = load_products()["mxc"]["packages"]
            if packages != ["mxc"]:
                raise ValueError("Rehearsal requires the canonical sole product catalog")
            files = artifacts(packages, arguments.version)
            expected = {path: sha256(path) for path in files.values()}
            repository = output / "repository"
            collect(files, repository)
        for runtime in ("linux-x86_64", "linux-aarch64"):
            command = [sys.executable, checkout / "eng/native/sbom.py", "--source", source, "--runtime-id", runtime]
            if environment.get("MXC_CYCLONEDX_TARGET_DIR"):
                command.extend(["--tool-target-dir", environment["MXC_CYCLONEDX_TARGET_DIR"]])
            run(command,
                cwd=checkout, environment=native_environment(environment, runtime))
        run([sys.executable, checkout / "eng/package/maven_sbom.py"], cwd=checkout, environment=environment)
        jar = repository / next(path for path in files if path.name == "mxc-" + arguments.version + ".jar")
        environment.update(MXC_CANDIDATE_JAR=str(jar), MXC_CANDIDATE_POM=str(jar.with_suffix(".pom")),
                           MXC_CANDIDATE_VERSION=arguments.version, MXC_CANDIDATE_SHA256=sha256(jar))
        run([sys.executable, checkout / "eng/package/inventory.py", "--jar", jar, "--pom", jar.with_suffix(".pom")],
            cwd=checkout, environment=environment)
        staging = output / "central-staging"
        shutil.copytree(repository, staging)
        # Standard archive goals bind the main and both attachments to MavenProject.
        # Register already generated sources, but run no compiler, generator or clean
        # goal. Every archive must remain byte-identical to the inspected candidate.
        run([checkout / "mvnw", "-B", "-ntp", *shlex.split(environment.get("MXC_MAVEN_ARGS", "")),
             "-f", checkout / "modules/mxc/pom.xml", "-Prelease",
             "org.codehaus.mojo:build-helper-maven-plugin:3.6.1:add-source@generated-sdk-sources",
             "org.apache.maven.plugins:maven-jar-plugin:3.5.1:jar",
             "org.apache.maven.plugins:maven-source-plugin:3.4.0:jar-no-fork",
             "org.apache.maven.plugins:maven-javadoc-plugin:3.12.0:jar",
             "org.sonatype.central:central-publishing-maven-plugin:0.12.0:publish",
             "-Dgpg.skip=true", "-DskipUpload=true", "-DautoPublish=false", "-DignorePublishedComponents=false",
             "-DcentralBaseUrl=http://127.0.0.1:9", "-DcentralSnapshotsUrl=http://127.0.0.1:9",
             "-Dchecksums=ALL", "-DstagingDirectory=" + str(staging), "-DoutputDirectory=" + str(output / "central")],
            cwd=checkout, environment=environment)
        with working_directory(checkout):
            if expected != {path: sha256(path) for path in expected}:
                raise ValueError("Central binding changed a previously inspected product artifact")
        bundle = output / "central/central-bundle.zip"
        validate_unsigned_bundle(bundle, repository, files)
        negatives = bundle_negatives(bundle, repository, files, output)
        sidecars = {}
        for name in ("maven-product", "native-linux-x86_64", "native-linux-aarch64"):
            path = checkout / "target/release/sbom" / (name + ".cdx.json")
            value = json.loads(path.read_text())
            if value.get("specVersion") != "1.6":
                raise ValueError("A release sidecar is not the fixed CycloneDX format")
            sidecars[name] = {"path": str(path), "sha256": sha256(path)}
            if name != "maven-product":
                runtime = name.removeprefix("native-")
                manifest = json.loads((native_root / runtime / "runtime.json").read_text())
                sidecars[name].update(runtimeId=runtime, targetTriple=manifest["targetTriple"],
                                     nativeSha256=sha256(native_root / runtime / "native/libmxc_ffi.so"))
            else:
                sidecars[name]["mainJarSha256"] = sha256(jar)
        consumer_receipt = None
        if arguments.consumer:
            host_directory = output / "consumer-evidence"
            cpu = os.uname().machine.lower()
            runtime = "linux-" + {"amd64": "x86_64", "arm64": "aarch64"}.get(cpu, cpu)
            host_file = host_directory / (runtime + ".json")
            host_file.unlink(missing_ok=True)
            environment["MXC_PACKAGING_HOST_EVIDENCE"] = str(host_directory)
            run([sys.executable, checkout / "tests/consumer/package/check.py"], cwd=checkout, environment=environment)
            consumer_receipt = {"runtimeId": runtime, "sha256": sha256(host_file)}
        result = {**identity, "product": "io.github.izuloom.korda:mxc", "mainJarSha256": sha256(jar),
                  "files": {path.as_posix(): {"sha256": sha256(repository / path), "bytes": (repository / path).stat().st_size} for path in files},
                  "sboms": sidecars, "bundle": str(bundle), "bundleSha256": sha256(bundle),
                  "negativeBundleCases": negatives, "localConsumerExecuted": consumer_receipt is not None,
                  "consumerReceipt": consumer_receipt,
                  "uploadEnabled": False, "signaturesVerified": False, "completeAcceptance": False,
                  "evidenceLevel": "unsigned_local_assembly",
                  "pending": ["Final independent review of the integrated mxc commit", "Complete same-candidate CPU/backend acceptance matrix",
                              "Separately authorized signing inputs and detached-signature verification"]}
        (output / "rehearsal.json").write_text(json.dumps(result, sort_keys=True, indent=2) + "\n")
        print("Unsigned local assembly verified; product acceptance and signatures remain pending: " + str(output / "rehearsal.json"))
        return 0
    except (OSError, ET.ParseError, ValueError, AssertionError, subprocess.CalledProcessError) as error:
        print("FAILED local rehearsal: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
