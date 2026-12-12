"""Collect, sign and publish the exact Maven packages owned by one product."""

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from urllib.parse import urlencode

from check_release_pom import check
from products import GROUP, STABLE_VERSION, load_products, unique_keys
from release_tag import check as check_tag

GROUP_PATH = Path(*GROUP.split("."))
SUFFIXES = (".pom", ".jar", "-sources.jar", "-javadoc.jar")
SIDECARS = (".asc", ".md5", ".sha1", ".sha256", ".sha512")
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
PORTAL = "https://central.sonatype.com/api/v1/publisher"
CONTROL_ROOT = Path(__file__).resolve().parents[2]
READBACK_PROTOCOL = 1
READBACK_RECEIPT_FIELDS = {
    "protocol", "product", "version", "source_commit", "main_jar_sha256",
    "repository", "integration_verified", "executed_modes",
}
LEGACY_SOURCE = "26191a0c92f611b55055d427abee7ccc61aa5a7e"
# Audited immutable public bytes, Design 3020027, single-artifact-distribution.
# This is exclusively a read-only historical replay, never a publish fallback.
LEGACY_HASHES = {
    "mxc-0.1.0.pom": "0bd9bd7728c3a757867e0e90100fcf97bd49e79ecbf5cd312d64475a2a9bb212",
    "mxc-0.1.0.jar": "1c83aa274059d5c5a279c2da51de174a9475794d4a5691c8aae7c2e9cfaafeba",
    "mxc-0.1.0-sources.jar": "38ecc35e061e8549020cdb88988c8576edfdd9a4a5fa3a2fe4acb59fc057d1ba",
    "mxc-0.1.0-javadoc.jar": "877273b1082427118a58ffb3cf9a422593e4f7436a141fcd47fd7637f8049e80",
}


class BlockedVerification(Exception):
    """A required task-owned acceptance step or its evidence is unavailable."""


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def source_commit():
    value = subprocess.check_output(["git", "rev-parse", "--verify", "HEAD"], text=True).strip()
    if not re.fullmatch(r"[0-9a-f]{40}", value):
        raise ValueError("Public readback requires the exact tested source commit")
    return value


def readback_route(product, version, source, files, downloaded):
    """Select by reviewed identity, never by tagged smoke metadata or failure."""
    if product != "mxc":
        raise ValueError("No independent public-readback consumer is registered for this product")
    expected = set(artifacts(["mxc"], version))
    if set(files) != expected:
        raise ValueError("MXC readback requires exactly its POM/main/source/Javadoc artifacts")
    if version != "0.1.0":
        return "sdk"
    if source != LEGACY_SOURCE:
        raise ValueError("Historical Hello replay requires the exact audited source commit")
    for path in expected:
        if sha256(downloaded / path) != LEGACY_HASHES[path.name]:
            raise ValueError(f"Historical Hello artifact differs from the immutable audited fingerprint: {path}")
    return "immutable-hello"


def run_sdk_consumer(product, version, source, downloaded, files):
    """Dispatch the trusted JVM gate against downloaded bytes and require its receipt.

    Protocol 1 is an internal CI handshake. The JVM driver
    receives MXC_CANDIDATE_{PROTOCOL,REPOSITORY,VERSION,SHA256,SOURCE,RESULT}.
    RESULT must be newly written JSON with exactly READBACK_RECEIPT_FIELDS:
    the supplied identities, integration_verified=true and executed_modes
    containing classpath and jpms. Missing drivers/receipts stay blocked. This
    function does not implement, synthesize or claim a real consumer itself.
    """
    downloaded = downloaded.resolve()
    before = {path: sha256(downloaded / path) for path in files}
    jar = GROUP_PATH / "mxc" / version / f"mxc-{version}.jar"
    expected = {
        "protocol": READBACK_PROTOCOL, "product": product, "version": version,
        "source_commit": source, "main_jar_sha256": before[jar], "repository": str(downloaded),
    }
    runner = CONTROL_ROOT / "tests/integration/jvm/check.py"
    if not runner.is_file():
        raise BlockedVerification("The trusted independent JVM consumer is unavailable")
    with tempfile.TemporaryDirectory(prefix="mxc-readback-result-") as temporary:
        receipt_path = Path(temporary) / "result.json"
        environment = os.environ.copy()
        environment.update({
            "MXC_CANDIDATE_PROTOCOL": str(READBACK_PROTOCOL),
            "MXC_CANDIDATE_REPOSITORY": str(downloaded),
            "MXC_CANDIDATE_VERSION": version,
            "MXC_CANDIDATE_SHA256": before[jar],
            "MXC_CANDIDATE_SOURCE": source,
            "MXC_CANDIDATE_RESULT": str(receipt_path),
        })
        result = subprocess.run([sys.executable, str(runner), "--readback"],
                                cwd=CONTROL_ROOT, env=environment)
        # A driver cannot replace the downloaded SDK and still supply a receipt
        # for the earlier digest. Recheck all four artifacts, not only the main.
        if before != {path: sha256(downloaded / path) for path in files}:
            raise ValueError("The consumer modified the downloaded public artifact set")
        if result.returncode == 2:
            raise BlockedVerification("The required independent JVM consumer is unavailable or blocked")
        if result.returncode:
            raise ValueError(f"Independent public JVM consumer failed with exit {result.returncode}")
        if not receipt_path.is_file():
            raise BlockedVerification("The JVM driver did not acknowledge the downloaded-artifact protocol")
        if receipt_path.is_symlink():
            raise ValueError("Consumer receipt must be a newly written regular JSON file")
        receipt = json.loads(receipt_path.read_text(encoding="utf-8"), object_pairs_hook=unique_keys)
        if not isinstance(receipt, dict) or set(receipt) != READBACK_RECEIPT_FIELDS:
            raise ValueError("Consumer receipt has an incomplete or unexpected protocol schema")
        if type(receipt["protocol"]) is not int or any(receipt[key] != value for key, value in expected.items()):
            raise ValueError("Consumer receipt does not match the downloaded candidate identity")
        if receipt["integration_verified"] is not True or \
                not isinstance(receipt["executed_modes"], list) or \
                not all(isinstance(mode, str) for mode in receipt["executed_modes"]) or \
                sorted(receipt["executed_modes"]) != ["classpath", "jpms"]:
            raise ValueError("Consumer receipt must prove real classpath and JPMS execution")


def artifacts(packages, version):
    """Map each public repository path to its local Maven build output."""
    files = {}
    for package in packages:
        module = Path("modules") / package
        for suffix in SUFFIXES:
            name = f"{package}-{version}{suffix}"
            path = GROUP_PATH / package / version / name
            files[path] = module / "pom.xml" if suffix == ".pom" else module / "target" / name
    return files


def collect(files, candidate):
    for path, source in files.items():
        target = candidate / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)


def candidate_digest(candidate, files):
    """Bind the tested artifacts and their Maven repository paths."""
    candidate = candidate.resolve(strict=True)
    hashes = {}
    for path in files:
        artifact = candidate / path
        if any(part.is_symlink() for part in (artifact, *artifact.parents)
               if part.is_relative_to(candidate)) or not artifact.is_file():
            raise ValueError(f"Candidate is missing a regular Maven artifact: {path}")
        hashes[path.as_posix()] = sha256(artifact)
    record = json.dumps(hashes, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(record).hexdigest()


def validate_bundle(bundle, candidate, files):
    expected = {path.as_posix() + suffix for path in files for suffix in ("", *SIDECARS)}
    with zipfile.ZipFile(bundle) as archive:
        names = [entry.filename for entry in archive.infolist() if not entry.is_dir()]
        if sorted(names) != sorted(expected):
            raise ValueError("Central bundle must contain exactly the selected artifacts, signatures and checksums")
        for path in files:
            name = path.as_posix()
            checksums = {algorithm: hashlib.new(algorithm, usedforsecurity=False) for algorithm in CHECKSUMS}
            with archive.open(name) as actual, (candidate / path).open("rb") as tested:
                while True:
                    chunk = actual.read(1024 * 1024)
                    if chunk != tested.read(1024 * 1024):
                        raise ValueError(f"Signed bundle differs from tested artifact: {path}")
                    if not chunk:
                        break
                    for digest in checksums.values():
                        digest.update(chunk)
            for algorithm, digest in checksums.items():
                if archive.read(f"{name}.{algorithm}").strip() != digest.hexdigest().encode("ascii"):
                    raise ValueError(f"Bundle checksum differs from tested artifact: {name}.{algorithm}")
            signature = archive.read(name + ".asc")
            if not signature.startswith(b"-----BEGIN PGP SIGNATURE-----"):
                raise ValueError(f"Missing armored signature for {path}")


def exact_signed_bundle(candidate, files, output, expected_digest, *, rehearsal):
    candidate = candidate.resolve(strict=True)
    output = output.resolve()
    if output.is_relative_to(candidate):
        raise ValueError("Write the signed bundle outside the tested Maven repository")
    output.parent.mkdir(parents=True, exist_ok=True)
    environment = dict(os.environ)
    for name in ("CENTRAL_USERNAME", "CENTRAL_PASSWORD", "MAVEN_GPG_KEY", "MAVEN_GPG_PASSPHRASE"):
        environment.pop(name, None)
    with tempfile.TemporaryDirectory(prefix="mxc-sign-", dir=output.parent) as temporary:
        scratch = Path(temporary)
        home = scratch / "gnupg"
        home.mkdir(mode=0o700)

        def gpg(action, arguments, *, data=None):
            result = subprocess.run(
                ["gpg", "--no-options", "--homedir", home.name, "--batch", "--no-tty", *arguments],
                input=data, capture_output=True, env=environment, cwd=scratch,
            )
            if result.returncode:
                raise ValueError(f"GPG could not {action} (exit {result.returncode})")
            return result.stdout

        try:
            if rehearsal:
                passphrase = b""
                gpg("generate the rehearsal key", ["--pinentry-mode", "loopback", "--passphrase-fd", "0",
                     "--quick-generate-key", "Korda Release Rehearsal <release-rehearsal@example.invalid>",
                     "rsa3072", "sign", "1d"], data=b"\n")
            else:
                key = os.environ["MAVEN_GPG_KEY"].strip()
                passphrase = os.environ["MAVEN_GPG_PASSPHRASE"].encode("utf-8")
                if any(character in passphrase for character in (b"\r", b"\n", b"\x00")):
                    raise ValueError("The GPG passphrase must fit on one input line")
                if key.startswith("-----BEGIN PGP PRIVATE KEY BLOCK-----"):
                    private_key = key.replace("\\r\\n", "\n").replace("\\n", "\n").encode("ascii")
                else:
                    try:
                        private_key = base64.b64decode("".join(key.split()), validate=True)
                    except ValueError as error:
                        raise ValueError("MAVEN_GPG_KEY must contain an armored or base64-encoded OpenPGP key") from error
                gpg("import the publishing key", ["--import"], data=private_key)

            records = gpg("inspect the signing key", ["--with-colons", "--list-secret-keys"]).splitlines()
            fingerprints = [record.split(b":")[9].decode("ascii") for previous, record in zip(records, records[1:])
                            if previous.startswith(b"sec:") and record.startswith(b"fpr:")]
            if len(fingerprints) != 1 or not re.fullmatch(r"[0-9A-F]{40}|[0-9A-F]{64}", fingerprints[0]):
                raise ValueError("The signing key must identify one OpenPGP primary fingerprint")
            fingerprint, = fingerprints

            snapshot = scratch / "candidate"
            for path in files:
                staged = snapshot / path
                staged.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(candidate / path, staged)
            if candidate_digest(snapshot, files) != expected_digest:
                raise ValueError("The signing inputs differ from the verified Maven artifacts")
            bundle = scratch / "central-bundle.zip"
            with zipfile.ZipFile(bundle, "w", compression=zipfile.ZIP_DEFLATED) as archive:
                for path in files:
                    artifact = snapshot / path
                    signature = artifact.with_name(artifact.name + ".asc")
                    name = path.as_posix()
                    gpg(f"sign {name}", ["--pinentry-mode", "loopback", "--passphrase-fd", "0",
                        "--local-user", fingerprint, "--digest-algo", "SHA256", "--armor",
                        "--output", signature.relative_to(scratch).as_posix(),
                        "--detach-sign", artifact.relative_to(scratch).as_posix()], data=passphrase + b"\n")
                    archive.write(artifact, name)
                    archive.write(signature, name + ".asc")
                    with artifact.open("rb") as data:
                        for algorithm in CHECKSUMS:
                            digest = hashlib.file_digest(data, lambda: hashlib.new(algorithm, usedforsecurity=False))
                            archive.writestr(f"{name}.{algorithm}", digest.hexdigest())
                            data.seek(0)
            validate_bundle(bundle, snapshot, files)
            with zipfile.ZipFile(bundle) as archive:
                for path in files:
                    status = gpg(f"verify the detached signature for {path}",
                                 ["--no-auto-key-retrieve", "--status-fd", "1", "--verify", "-",
                                  (snapshot / path).relative_to(scratch).as_posix()],
                                 data=archive.read(path.as_posix() + ".asc"))
                    valid = [line.split() for line in status.splitlines() if line.startswith(b"[GNUPG:] VALIDSIG ")]
                    invalid = (b"EXPSIG", b"EXPKEYSIG", b"REVKEYSIG")
                    if (len(valid) != 1 or valid[0][-1] != fingerprint.encode("ascii")
                            or any(line.startswith(b"[GNUPG:] " + reason + b" ")
                                   for reason in invalid for line in status.splitlines())):
                        raise ValueError(f"Detached signature does not verify with the selected signing key: {path}")
            if candidate_digest(candidate, files) != expected_digest:
                raise ValueError("The tested Maven artifacts changed during signing")
            bundle.replace(output)
        finally:
            # Stop the private agent before deleting the temporary keyring.
            subprocess.run(["gpgconf", "--homedir", home.name, "--kill", "gpg-agent"],
                           env=environment, cwd=scratch, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    print(f"Verified signed product bundle at {output}", flush=True)
    return output


def signed_bundle(product, packages, version, candidate, files):
    output = (Path("target") / f"central-{product}-{version}").resolve()
    selection = ",".join(f"modules/{package}" for package in packages)
    # Only selected projects execute the signing and staging goals. Maven resolves
    # dependencies within that reactor and Sonatype assembles one bundle at the end.
    build_env = os.environ.copy()
    for key in ("CENTRAL_USERNAME", "CENTRAL_PASSWORD"):
        build_env.pop(key, None)
    subprocess.run([
        "./mvnw", "-B", "-ntp", "-pl", selection, "-Prelease", "clean", "verify",
        "org.sonatype.central:central-publishing-maven-plugin:0.12.0:publish",
        "-DskipUpload=true", f"-DoutputDirectory={output}",
    ], check=True, env=build_env)
    bundle = output / "central-bundle.zip"
    validate_bundle(bundle, candidate, files)
    print(f"Verified signed product bundle at {bundle}", flush=True)
    return bundle


def upload(product, version, bundle):
    credential = os.environ["CENTRAL_USERNAME"] + ":" + os.environ["CENTRAL_PASSWORD"]
    token = base64.b64encode(credential.encode()).decode("ascii")
    # curl reads authorization from stdin. Its process arguments and logs contain no token.
    config = f'header = "Authorization: Bearer {token}"\n'
    curl = ["curl", "--config", "-", "--fail", "--silent", "--show-error", "--max-time", "300"]
    query = urlencode({"name": f"{product}-v{version}", "publishingType": "AUTOMATIC"})
    result = subprocess.check_output(
        [*curl, "--form", f"bundle=@{bundle};type=application/octet-stream", f"{PORTAL}/upload?{query}"],
        input=config, text=True,
    )
    deployment = uuid.UUID(result.strip())
    print(f"Central deployment {deployment}", flush=True)
    deadline = time.monotonic() + 1800
    while time.monotonic() < deadline:
        data = subprocess.check_output(
            [*curl, "--request", "POST", "--retry", "3", f"{PORTAL}/status?id={deployment}"],
            input=config, text=True,
        )
        status = json.loads(data)
        state = status["deploymentState"]
        if state == "PUBLISHED":
            return
        if state == "FAILED":
            raise ValueError(f"Central rejected {deployment}: {status.get('errors', {})}")
        time.sleep(15)
    raise ValueError(f"Central deployment {deployment} is still pending")


def readback(registry, candidate, files, downloaded):
    """Distinguish an absent product, an incomplete publication and an exact match."""
    present = 0
    for path in files:
        url = registry.rstrip("/") + "/" + path.relative_to(GROUP_PATH).as_posix()
        local = downloaded / path
        local.parent.mkdir(parents=True, exist_ok=True)
        code = subprocess.check_output([
            "curl", "--silent", "--show-error", "--location", "--retry", "3", "--max-time", "45",
            "--output", str(local), "--write-out", "%{http_code}", url,
        ], text=True)
        if code == "404":
            continue
        if code != "200":
            raise ValueError(f"Public registry returned HTTP {code} for {url}")
        if sha256(local) != sha256(candidate / path):
            raise ValueError(f"Public artifact differs from the tested candidate: {path}")
        present += 1
    if present == len(files):
        return "published"
    return "partial" if present else "missing"


def verify_public(args, spec, files):
    registry = os.environ.get("REGISTRY", f"https://repo.maven.apache.org/maven2/{GROUP_PATH.as_posix()}")
    with tempfile.TemporaryDirectory() as temporary:
        downloaded = Path(temporary)
        for attempt in range(25):
            state = readback(registry, args.candidate, files, downloaded)
            if args.command == "status":
                if state == "partial":
                    raise ValueError("Only part of the product is public; inspect the existing Central deployment")
                print(state)
                return
            if state == "published":
                break
            if attempt == 24:
                raise ValueError("Timed out waiting for every public product artifact")
            time.sleep(15)
        source = source_commit()
        route = readback_route(args.product, args.version, source, files, downloaded)
        if route == "immutable-hello":
            jar = downloaded / GROUP_PATH / "mxc" / "0.1.0" / "mxc-0.1.0.jar"
            output = subprocess.check_output(["java", "-jar", str(jar)], text=True)
            if output.splitlines() != ["Hello, World!"]:
                raise ValueError("The immutable historical Hello JAR failed its audited replay")
        else:
            run_sdk_consumer(args.product, args.version, source, downloaded, files)
        print(f"Verified {len(files)} public files for {args.product} {args.version} ({route})")


def verify_upload_request(product, version):
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    live = check_tag(os.environ["GITHUB_REF"], os.environ["GITHUB_SHA"], event,
                     os.environ["EXPECTED_TAG_OID"], kind=os.environ["GITHUB_EVENT_NAME"])
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if (live["product"], live["version"], live["commit"]) != (product, version, commit):
        raise ValueError("The signed checkout and coordinates must match the live release tag")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("collect", "status", "bundle", "publish", "verify", "rehearse"))
    parser.add_argument("product")
    parser.add_argument("version")
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--candidate-sha256", help="Verified SHA-256 of the Maven repository artifact inventory")
    parser.add_argument("--bundle-output", type=Path)
    parser.add_argument("--check-consumer", action="store_true", help="Run the public readback consumer locally during rehearsal")
    args = parser.parse_args()
    if not (re.fullmatch(STABLE_VERSION, args.version) or
            (args.command == "collect" and args.version == "0-SNAPSHOT")):
        parser.error("Expected a tag release version (or 0-SNAPSHOT for a development build)")
    try:
        if args.check_consumer and args.command != "rehearse":
            raise ValueError("--check-consumer is only available for rehearsal")
        spec = load_products()[args.product]
        packages = spec["packages"]
        if args.product == "mxc" and packages != ["mxc"]:
            raise ValueError("MXC owns exactly one public product artifact")
        if args.product == "mxc" and args.version == "0.1.0" and args.command not in ("status", "verify"):
            raise ValueError("The immutable mxc 0.1.0 Hello release permits read-only status/verify only")
        if args.command == "rehearse" and args.product != "mxc":
            raise ValueError("No exact-artifact rehearsal is registered for this product")
        if args.product == "mxc" and args.command in ("bundle", "publish") and not args.candidate_sha256:
            raise BlockedVerification("Signing requires the verified candidate digest")
        files = artifacts(packages, args.version)
        if args.command == "collect":
            collect(files, args.candidate)
        for package in packages:
            pom = args.candidate / GROUP_PATH / package / args.version / f"{package}-{args.version}.pom"
            check(ET.parse(pom).getroot(), package, args.version)
        if args.candidate_sha256 and candidate_digest(args.candidate, files) != args.candidate_sha256:
            raise ValueError("The candidate files differ from the verified artifact digest")
        if args.command in ("bundle", "publish", "rehearse"):
            rehearsal = args.command == "rehearse"
            if args.product == "mxc":
                if args.command == "publish":
                    verify_upload_request(args.product, args.version)
                digest = args.candidate_sha256 or candidate_digest(args.candidate, files)
                if args.check_consumer:
                    run_sdk_consumer(args.product, args.version, source_commit(), args.candidate, files)
                output = args.bundle_output or Path("target") / f"central-{args.product}-{args.version}" / "central-bundle.zip"
                bundle = exact_signed_bundle(args.candidate, files, output, digest, rehearsal=rehearsal)
            else:
                bundle = signed_bundle(args.product, packages, args.version, args.candidate, files)
            if args.command == "publish":
                verify_upload_request(args.product, args.version)
                upload(args.product, args.version, bundle)
        elif args.command in ("status", "verify"):
            verify_public(args, spec, files)
    except BlockedVerification as exc:
        parser.exit(2, f"BLOCKED {args.command} {args.product}: {exc}\n")
    except (ValueError, KeyError, OSError, ET.ParseError, subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"Cannot {args.command} {args.product}: {exc}\n")


if __name__ == "__main__":
    main()
