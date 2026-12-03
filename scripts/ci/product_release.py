"""Collect, sign and publish the exact Maven packages owned by one product."""

import argparse
import base64
import filecmp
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
from products import GROUP, STABLE_VERSION, load_products
from release_tag import check as check_tag

GROUP_PATH = Path(*GROUP.split("."))
SUFFIXES = (".pom", ".jar", "-sources.jar", "-javadoc.jar")
SIDECARS = (".asc", ".md5", ".sha1", ".sha256", ".sha512")
PORTAL = "https://central.sonatype.com/api/v1/publisher"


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


def validate_bundle(bundle, candidate, files):
    expected = {str(path) + suffix for path in files for suffix in ("", *SIDECARS)}
    with zipfile.ZipFile(bundle) as archive:
        names = [entry.filename for entry in archive.infolist() if not entry.is_dir()]
        if sorted(names) != sorted(expected):
            raise ValueError("Central bundle must contain exactly the selected artifacts, signatures and checksums")
        for path in files:
            with archive.open(str(path)) as actual, (candidate / path).open("rb") as tested:
                while True:
                    chunk = actual.read(1024 * 1024)
                    if chunk != tested.read(1024 * 1024):
                        raise ValueError(f"Signed bundle differs from tested artifact: {path}")
                    if not chunk:
                        break
            signature = archive.read(str(path) + ".asc")
            if not signature.startswith(b"-----BEGIN PGP SIGNATURE-----"):
                raise ValueError(f"Missing armored signature for {path}")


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
        if not filecmp.cmp(local, candidate / path, shallow=False):
            raise ValueError(f"Public artifact differs from the tested candidate: {path}")
        present += 1
    if present == len(files):
        return "published"
    return "partial" if present else "missing"


def verify_public(args, spec, files):
    registry = os.environ.get("REGISTRY", f"https://repo.maven.apache.org/maven2/{GROUP_PATH}")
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
        for package, expected in spec["smoke"].items():
            jar = downloaded / GROUP_PATH / package / args.version / f"{package}-{args.version}.jar"
            output = subprocess.check_output(["java", "-jar", str(jar)], text=True)
            if output.splitlines() != [expected]:
                raise ValueError(f"The public {package} JAR failed its smoke check")
        print(f"Verified {len(files)} public files for {args.product} {args.version}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("collect", "status", "bundle", "publish", "verify"))
    parser.add_argument("product")
    parser.add_argument("version")
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    if not (re.fullmatch(STABLE_VERSION, args.version) or
            (args.command == "collect" and args.version == "0-SNAPSHOT")):
        parser.error("Expected a tag release version (or 0-SNAPSHOT for a development build)")
    try:
        spec = load_products()[args.product]
        packages = spec["packages"]
        files = artifacts(packages, args.version)
        if args.command == "collect":
            collect(files, args.candidate)
        for package in packages:
            pom = args.candidate / GROUP_PATH / package / args.version / f"{package}-{args.version}.pom"
            check(ET.parse(pom).getroot(), package, args.version)
        if args.command in ("bundle", "publish"):
            bundle = signed_bundle(args.product, packages, args.version, args.candidate, files)
            if args.command == "publish":
                event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
                live = check_tag(os.environ["GITHUB_REF"], os.environ["GITHUB_SHA"], event,
                                 os.environ["EXPECTED_TAG_OID"], kind=os.environ["GITHUB_EVENT_NAME"])
                commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
                if (live["product"], live["version"], live["commit"]) != (args.product, args.version, commit):
                    raise ValueError("The signed checkout and coordinates must match the live release tag")
                upload(args.product, args.version, bundle)
        elif args.command in ("status", "verify"):
            verify_public(args, spec, files)
    except (ValueError, KeyError, OSError, ET.ParseError, subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"Cannot {args.command} {args.product}: {exc}\n")


if __name__ == "__main__":
    main()
