#!/usr/bin/env python3
"""Verify an independently reviewed mxc cohort and its local publication evidence."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/ci"))
from check_release_pom import materialize
from product_release import GROUP_PATH, SUFFIXES, sha256, validate_bundle
from products import GROUP, MAVEN, STABLE_VERSION, load_products, unique_keys
from rehearse import validate_unsigned_bundle
from runtimes import LINUX, RUNTIME_SETS, library_name


def load_json(path):
    return json.loads(Path(path).read_text(), object_pairs_hook=unique_keys)


def release_version(receipt):
    version = receipt["candidateVersion"]
    if (receipt.get("product") != GROUP + ":mxc" or not isinstance(version, str)
            or not re.fullmatch(STABLE_VERSION, version) or version == "0.1.0"):
        raise ValueError("Release receipt must identify the stable MXC SDK candidate")
    return version


def verify_requested_source(receipt, environment):
    requested = environment.get("MXC_RELEASE_SOURCE")
    if not requested:
        return
    names = {environment.get("MXC_RELEASE_PRODUCT"), environment.get("MXC_RELEASE_MODULE")} - {None, ""}
    root = environment.get("MXC_RELEASE_SOURCE_ROOT")
    if (names != {"mxc"} or environment.get("MXC_RELEASE_VERSION") != receipt["candidateVersion"]
            or not root or not re.fullmatch(r"[0-9a-f]{40}", requested)):
        raise ValueError("The release request must identify the reviewed MXC product, version and source checkout")
    head = subprocess.check_output(["git", "rev-parse", "--verify", "HEAD"], cwd=root, text=True).strip()
    reviewed = receipt["sourceCommit"]
    if head != requested or subprocess.run(["git", "merge-base", "--is-ancestor", reviewed, requested], cwd=root).returncode:
        raise ValueError("The requested release checkout does not contain the reviewed source")
    changes = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", reviewed, requested], cwd=root)
    status = subprocess.check_output(["git", "status", "--porcelain=v1", "-z", "--no-renames",
                                      "--untracked-files=all", "--ignore-submodules=none"], cwd=root)
    changed_paths = {path for path in changes.split(b"\0") if path}
    # With rename detection disabled, each porcelain entry is one XY status, a space and a path.
    changed_paths.update(entry[3:] for entry in status.split(b"\0") if entry)
    records = {b"docs/reviews/mxc-implementation.json", b"docs/reviews/mxc-implementation.md"}
    if changed_paths - records:
        raise ValueError("The requested release checkout changes the reviewed product or verification inputs")


def verify_candidate_pom(pom, source, version):
    original = subprocess.check_output(["git", "show", source + ":modules/mxc/pom.xml"], cwd=ROOT)
    if pom.read_bytes() != materialize(original, "mxc", ["mxc"], version):
        raise ValueError("The staged consumer POM differs from the reviewed source at the rehearsed version")


def reviewed_sbom_timestamp(receipt):
    source = receipt["sourceCommit"]
    if not isinstance(source, str) or not re.fullmatch(r"[0-9a-f]{40}", source):
        raise ValueError("The rehearsal must identify the exact reviewed source commit")
    epoch = int(subprocess.check_output(["git", "show", "-s", "--format=%ct", source, "--"], cwd=ROOT))
    if type(receipt.get("sourceDateEpoch")) is not int or receipt["sourceDateEpoch"] != epoch:
        raise ValueError("The rehearsal sourceDateEpoch differs from the reviewed Git commit timestamp")
    return datetime.fromtimestamp(epoch, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_reviewed_sbom(name, item, timestamp):
    contents = Path(item["path"]).read_bytes()
    if hashlib.sha256(contents).hexdigest() != item["sha256"]:
        raise ValueError("SBOM changed after release inventory: " + name)
    value = json.loads(contents, object_pairs_hook=unique_keys)
    if value["metadata"].get("timestamp") != timestamp:
        raise ValueError("SBOM timestamp differs from the reviewed Git commit: " + name)
    return value


def verify_consumer(receipt, directory):
    observation = receipt["consumerReceipt"]
    runtime = observation["runtimeId"]
    if runtime != LINUX:
        raise ValueError("Unknown release consumer runtime")
    path = directory / "consumer-evidence" / (runtime + ".json")
    if sha256(path) != observation["sha256"]:
        raise ValueError("Local consumer report changed after rehearsal")
    report = load_json(path)
    cpu = report["host"]["cpu"].lower()
    if (cpu not in {"amd64", "x86_64"}
            or report["host"]["system"] != "Linux" or report["runtimeId"] != runtime
            or report["candidateVersion"] != receipt["candidateVersion"]
            or report["candidateSha256"] != receipt["mainJarSha256"]
            or report["evidenceLevel"] != "matching_cpu_consumer_executed"
            or report["emptyMavenRepository"] is not True):
        raise ValueError("Cold consumer report does not describe the rehearsed Linux candidate")
    native = {"runtimeId": runtime, "relativePath": "native/" + library_name(runtime),
              "librarySha256": receipt["sboms"]["native-" + runtime]["nativeSha256"]}
    executions = report["executions"]
    if (len(executions) != 2 or {row["mode"] for row in executions} != {"classpath", "JPMS"}
            or any(row["coldAndWarm"] is not True or any(row[key] != value for key, value in native.items())
                   for row in executions)
            or report["nativeImageRuntimeByMode"] != {"classpath": native, "jpms": native}):
        raise ValueError("The JVM and Native Image consumers did not load the rehearsed native bytes in both modes")


def verify_signatures(bundle, files, keyring, fingerprint):
    if not re.fullmatch(r"[A-F0-9]{40}|[A-F0-9]{64}", fingerprint):
        raise ValueError("The independent review must identify the exact signing-key fingerprint")
    with tempfile.TemporaryDirectory(prefix="mxc-signature-check-") as temporary:
        directory = Path(temporary)
        with zipfile.ZipFile(bundle) as archive:
            for index, path in enumerate(files):
                artifact = directory / (str(index) + ".artifact")
                signature = directory / (str(index) + ".asc")
                artifact.write_bytes(archive.read(path.as_posix()))
                signature.write_bytes(archive.read(path.as_posix() + ".asc"))
                completed = subprocess.run(["gpgv", "--status-fd", "1", "--keyring", str(keyring),
                                            str(signature), str(artifact)], capture_output=True, text=True)
                records = [line.split() for line in completed.stdout.splitlines() if line.startswith("[GNUPG:] VALIDSIG ")]
                if completed.returncode or len(records) != 1 or fingerprint not in (records[0][2], records[0][-1]):
                    raise ValueError("Detached signature does not verify with the reviewed publishing identity: " + path.as_posix())


def signature_requirements(bundle, keyring, local_profile, repository, expected, fingerprint):
    for supplied in (bundle, keyring):
        if supplied is not None and not supplied.resolve(strict=True).is_file():
            raise ValueError("The supplied signature input is not a regular file: " + str(supplied))
    if bundle is None or keyring is None:
        reason = "Detached signatures require a separately authorized signed bundle and public keyring"
        if local_profile and bundle is None and keyring is None:
            print("PENDING publication readiness: " + reason)
            return []
        return [reason]
    validate_bundle(bundle, repository, {path: repository / path for path in expected})
    keyring = keyring.resolve(strict=True)
    if shutil.which("gpgv") is None:
        return ["Install gpgv to verify the supplied detached signatures"]
    verify_signatures(bundle, expected, keyring, fingerprint)
    return []


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--review", type=Path, default=ROOT / "docs/reviews/mxc-implementation.json")
    parser.add_argument("--rehearsal", type=Path, default=os.environ.get("MXC_RELEASE_REHEARSAL"))
    parser.add_argument("--signed-bundle", type=Path, default=os.environ.get("MXC_RELEASE_SIGNED_BUNDLE"))
    parser.add_argument("--signature-keyring", type=Path, default=os.environ.get("MXC_RELEASE_SIGNATURE_KEYRING"))
    args = parser.parse_args()
    try:
        # Reuse the one canonical release/tag/readback/verifier implementation and
        # its real-Git safety regressions. This driver has no second product registry.
        subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "eng/ci/tests", "-v"], cwd=ROOT, check=True)
        subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "eng/release", "-v"], cwd=ROOT, check=True)
        if load_products()["mxc"]["packages"] != ["mxc"]:
            raise ValueError("Release catalog must contain the sole consumable MXC product")
        if ET.parse(ROOT / "modules/mxc/pom.xml").getroot().findtext(MAVEN + "version") != "0-SNAPSHOT":
            raise ValueError("Development POM was mutated by a local release rehearsal")
        spec = importlib.util.spec_from_file_location("mxc_independent_review", ROOT / "eng/release/check-review.py")
        review_module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(review_module)
        review, pending = review_module.validate(args.review)
        local_profile = review.get("validationProfile") == "local-linux-integration" and not os.environ.get("MXC_RELEASE_SOURCE")
        if os.environ.get("MXC_RELEASE_SOURCE") and review.get("validationProfile", "release") != "release":
            pending.append("The publishing workflow requires the separately reviewed full release matrix")
        if review.get("decision") == "approved" and subprocess.run(
                ["git", "merge-base", "--is-ancestor", review["reviewedCommit"], "origin/mxc"],
                cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            raise ValueError("The reviewed candidate must be integrated into the authorized mxc branch before release acceptance")
        if args.rehearsal is None:
            pending.append("Provide the executed local candidate rehearsal receipt for the reviewed mxc commit")
        else:
            receipt = load_json(args.rehearsal)
            if receipt["sourceCommit"] != review.get("reviewedCommit") or receipt["mainJarSha256"] != review.get("candidateSha256"):
                raise ValueError("Rehearsal and independent acceptance used different source or main JAR bytes")
            if receipt.get("uploadEnabled") is not False or receipt.get("evidenceLevel") != "unsigned_local_assembly":
                raise ValueError("Expected the maintained upload-disabled local assembly receipt")
            version = release_version(receipt)
            verify_requested_source(receipt, os.environ)
            timestamp = reviewed_sbom_timestamp(receipt)
            expected = {GROUP_PATH / "mxc" / version / ("mxc-" + version + suffix) for suffix in SUFFIXES}
            if set(receipt["files"]) != {path.as_posix() for path in expected}:
                raise ValueError("Release receipt does not identify exactly POM/main/source/Javadoc")
            repository = args.rehearsal.resolve().parent / "repository"
            jar = repository / (GROUP_PATH / "mxc" / version / ("mxc-" + version + ".jar"))
            verify_candidate_pom(jar.with_suffix(".pom"), receipt["sourceCommit"], version)
            bundle = args.rehearsal.resolve().parent / "central/central-bundle.zip"
            if sha256(jar) != receipt["mainJarSha256"] or sha256(bundle) != receipt["bundleSha256"]:
                raise ValueError("The local bundle or main JAR changed after rehearsal")
            validate_unsigned_bundle(bundle, repository, expected)
            for path in expected:
                if sha256(repository / path) != receipt["files"][path.as_posix()]["sha256"]:
                    raise ValueError("Release artifact changed after its recorded acceptance: " + path.as_posix())
            runtimes = set(RUNTIME_SETS["linux" if local_profile else "all"])
            if set(receipt["sboms"]) != {"maven-product", *("native-" + runtime for runtime in runtimes)}:
                raise ValueError("Release requires the Maven SBOM and one CycloneDX sidecar per required runtime")
            with zipfile.ZipFile(jar) as archive:
                packaged = {name.split("/")[2] for name in archive.namelist()
                            if name.startswith("META-INF/korda-mxc/") and name.endswith("/runtime.json")}
            if packaged != runtimes:
                raise ValueError("Release JAR has an unexpected runtime inventory")
            from sbom import validate_schema
            for name, item in receipt["sboms"].items():
                value = load_reviewed_sbom(name, item, timestamp)
                validate_schema(value)
                if name == "maven-product":
                    subject = value["metadata"]["component"]
                    if (subject.get("group"), subject["name"], subject["version"], item["mainJarSha256"]) != (
                            "io.github.izuloom.korda", "mxc", version, receipt["mainJarSha256"]):
                        raise ValueError("Maven SBOM belongs to another artifact")
                else:
                    runtime = name.removeprefix("native-")
                    with zipfile.ZipFile(jar) as archive:
                        prefix = "META-INF/korda-mxc/" + runtime + "/"
                        manifest = json.loads(archive.read(prefix + "runtime.json"), object_pairs_hook=unique_keys)
                        native_hash = hashlib.sha256(archive.read(prefix + "native/" + library_name(runtime))).hexdigest()
                    if (manifest["runtimeId"], manifest["sdkVersion"]) != (runtime, version):
                        raise ValueError("Embedded runtime manifest differs from the rehearsed runtime ID or SDK version")
                    if (item["runtimeId"], item["targetTriple"], item["nativeSha256"]) != (runtime, manifest["targetTriple"], native_hash):
                        raise ValueError("Native SBOM target is not associated with the embedded library")
                    if {"name": "cdx:rustc:sbom:target:triple", "value": item["targetTriple"]} not in value["metadata"]["properties"]:
                        raise ValueError("Native SBOM target property differs from its runtime manifest")
            if not receipt.get("localConsumerExecuted"):
                pending.append("Run the exact assembled candidate's cold-repository JVM/AOT consumer")
            else:
                verify_consumer(receipt, args.rehearsal.resolve().parent)
            pending.extend(signature_requirements(args.signed_bundle, args.signature_keyring, local_profile,
                                                  repository, expected, review.get("signingKeyFingerprint", "")))
        if pending:
            print("BLOCKED local release acceptance:\n- " + "\n- ".join(pending), file=sys.stderr)
            return 2
        if local_profile:
            print("PASSED current Linux candidate: reviewed source, exact-candidate lanes, cold consumers, SBOMs and local bundle")
        else:
            print("PASSED full release validation: reviewed source, all exact-candidate lanes, SBOMs and detached signatures")
        print("Upload disabled")
        return 0
    except (OSError, ET.ParseError, ValueError, AssertionError, KeyError, TypeError, subprocess.CalledProcessError) as error:
        print("FAILED local release acceptance: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
