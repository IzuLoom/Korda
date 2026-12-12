#!/usr/bin/env python3
"""Run one stage from a clean source checkout with the shared release stamp."""

import argparse
from hashlib import sha256
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from check_release_pom import check_generation_order, materialize
from eng.build.commands import maven_wrapper
from products import MAVEN, git, load_products

sys.path.insert(0, str(ROOT / "eng/native"))
from runtimes import LINUX, RUNTIME_SETS, host_runtime


def prime_maven_wrapper(environment):
    properties = (ROOT / ".mvn/wrapper/maven-wrapper.properties").read_text(encoding="utf-8")
    pins = [line.partition("=")[2].strip() for line in properties.splitlines()
            if line.partition("=")[0].strip() == "distributionSha256Sum"]
    if len(pins) != 1 or not re.fullmatch(r"[0-9a-fA-F]{64}", pins[0]):
        raise ValueError("The release stages require a SHA-256-pinned Maven distribution")
    arguments = [str(maven_wrapper(ROOT)), "--version"]
    for attempt in range(1, 4):
        completed = subprocess.run(arguments, cwd=ROOT, env=environment, encoding="utf-8", errors="replace",
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        print(completed.stdout, end="", flush=True)
        if completed.returncode == 0:
            return
        output = completed.stdout
        fetch_failed = any(line.startswith(("wget: Failed to fetch ", "curl: Failed to fetch "))
                           for line in output.splitlines())
        windows_transient = '"DownloadFile"' in output and re.search(r"\((?:408|429|5\d\d)\)", output)
        if attempt == 3 or not (fetch_failed or windows_transient):
            completed.check_returncode()
        print("Retrying the checksum-pinned Maven Wrapper download", file=sys.stderr, flush=True)
        time.sleep(attempt)


def apply_stamp(root, version, commit, digest):
    if git("rev-parse", "HEAD").decode().strip() != commit:
        raise ValueError("Release checkout differs from the selected source commit")
    if load_products(commit)["mxc"]["packages"] != ["mxc"]:
        raise ValueError("Expected one standalone MXC package")
    path = "modules/mxc/pom.xml"
    original = git("show", commit + ":" + path)
    stamped = (root / "stamp/pom.xml").read_bytes()
    if sha256(stamped).hexdigest() != digest or stamped != materialize(original, "mxc", ["mxc"], version):
        raise ValueError("Transferred POM does not match the release stamp and committed Maven model")
    pom = ROOT / path
    current = pom.read_bytes()
    if pom.is_symlink() or current not in (original, stamped):
        raise ValueError("Refusing to replace an unrelated Maven model")
    if current != stamped:
        check_generation_order(pom.parent, ET.fromstring(original).findtext(MAVEN + "version"), version)
        pom.write_bytes(stamped)
    else:
        check_generation_order(pom.parent, version, version)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=("native", "assemble", "consume"))
    parser.add_argument("--runtime", required=True, choices=RUNTIME_SETS["all"])
    parser.add_argument("--version", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--pom-sha256", required=True)
    parser.add_argument("--root", type=Path, required=True, help="Scratch directory containing stamp/pom.xml")
    parser.add_argument("--prepare", action="store_true", help="Provision build tools on a hosted runner")
    args = parser.parse_args()
    if Path.cwd().resolve() != ROOT or args.runtime != host_runtime():
        parser.error("Use the selected checkout root on the matching native host")
    if args.stage == "assemble" and args.runtime != LINUX:
        parser.error("Aggregate assembly requires the Linux x64 release host")
    root = args.root.resolve(strict=True)
    apply_stamp(root, args.version, args.commit, args.pom_sha256)
    environment = os.environ.copy()
    if args.prepare:
        prime_maven_wrapper(environment)
    if args.prepare and args.stage != "consume":
        from eng.build.prepare import prepare
        profile = "mxc-native-build" if args.stage == "native" else "mxc-abi-generator"
        environment.update(prepare(check=profile, install_system=args.runtime == LINUX))
    native = root / "native"
    release = root / "release"
    if args.stage == "native":
        driver = "produce.py"
        options = ["--runtime", args.runtime, "--output", native]
    elif args.stage == "assemble":
        driver = "assemble.py"
        options = ["--inputs", native, "--output", release]
    else:
        driver = "consume.py"
        options = ["--runtime", args.runtime, "--candidate", release / "candidate", "--output", root / "consumers"]
    subprocess.run([sys.executable, ROOT / "eng/release" / driver, "--version", args.version, *options],
                   check=True, env=environment)


if __name__ == "__main__":
    main()
