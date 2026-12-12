#!/usr/bin/env python3
"""Verify an assembled MXC Maven release on one matching host."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/ci"))
from product_release import artifacts
from products import STABLE_VERSION, unique_keys

sys.path.insert(0, str(ROOT / "eng/native"))
from runtimes import RUNTIME_SETS, library_name

spec = importlib.util.spec_from_file_location("mxc_package_consumer", ROOT / "tests/consumer/package/check.py")
consumer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(consumer)

PACKAGE = "io.github.izuloom.korda:mxc"
RUNTIMES = frozenset(RUNTIME_SETS["all"])
RESOURCES = "META-INF/korda-mxc/"


def fingerprints(repository, paths):
    result = {}
    for path in paths:
        file = repository / path
        if file.resolve(strict=True) != file or not file.is_file():
            raise ValueError("Maven artifact must be a regular file at its canonical path: " + path.as_posix())
        result[path.as_posix()] = consumer.digest(file)
    return result


def verify_aggregate(jar, version):
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        index = json.loads(archive.read(RESOURCES + "expected-runtimes.json"), object_pairs_hook=unique_keys)
        packaged = {name.split("/")[2] for name in names
                    if name.startswith(RESOURCES) and name.endswith("/runtime.json")}
        namespaces = {name.removeprefix(RESOURCES).split("/", 1)[0] for name in names
                      if name.startswith(RESOURCES) and not name.endswith("/")}
        if (set(index["runtimes"]) != RUNTIMES or packaged != RUNTIMES
                or namespaces != RUNTIMES | {"expected-runtimes.json"} or index["sdkVersion"] != version):
            raise ValueError("The candidate must contain exactly the three release runtimes at the requested SDK version")
        for runtime in sorted(RUNTIMES):
            prefix = RESOURCES + runtime + "/"
            manifest_name = prefix + "runtime.json"
            relative = "native/" + library_name(runtime)
            if names.count(manifest_name) != 1 or names.count(prefix + relative) != 1:
                raise ValueError("The candidate requires exactly one manifest and one library for " + runtime)
            manifest_bytes = archive.read(manifest_name)
            manifest = json.loads(manifest_bytes, object_pairs_hook=unique_keys)
            if ((manifest["runtimeId"], manifest["sdkVersion"]) != (runtime, version)
                    or hashlib.sha256(manifest_bytes).hexdigest() != index["runtimes"][runtime]["manifestSha256"]):
                raise ValueError("The packaged manifest identity does not match the aggregate index for " + runtime)
            libraries = [entry for entry in manifest["files"] if entry["role"] == "shared-library"]
            with archive.open(prefix + relative) as library:
                digest = hashlib.file_digest(library, "sha256").hexdigest()
            if len(libraries) != 1 or (libraries[0]["path"], libraries[0]["sha256"]) != (relative, digest):
                raise ValueError("The packaged library does not match the aggregate manifest for " + runtime)


def consume(repository, output, runtime, version):
    if re.fullmatch(STABLE_VERSION, version) is None:
        raise ValueError("Expected a stable MAJOR.MINOR.PATCH version")
    actual, relative = consumer.host_runtime()
    if actual != runtime:
        raise ValueError(f"Aggregate consumption for {runtime} requires a matching host, observed {actual}")
    repository = repository.resolve(strict=True)
    paths = tuple(artifacts(["mxc"], version))
    original = fingerprints(repository, paths)
    jar = next(path for path in paths if path.name == f"mxc-{version}.jar")
    inputs = argparse.Namespace(candidate_jar=repository / jar, candidate_pom=repository / jar.with_suffix(".pom"),
                                candidate_version=version, candidate_sha256=original[jar.as_posix()])
    output = output.resolve()
    if output.is_relative_to(repository):
        raise ValueError("Consumer output must be outside the immutable Maven candidate")
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".consume-", dir=output) as temporary:
        work = Path(temporary)
        product = consumer.candidate(inputs, work)
        verify_aggregate(product.jar, version)
        evidence = consumer.check_installed_product(work, product, runtime, relative, include_kotlin=True)
        if fingerprints(repository, paths) != original or fingerprints(work / "repository", paths) != original:
            raise ValueError("The original or installed Maven artifact set changed during consumption")
        receipt = {"package": PACKAGE, "candidateVersion": version, "candidateSha256": product.sha256,
                   "artifacts": original, **evidence}
        staged = work / "receipt.json"
        staged.write_text(json.dumps(receipt, sort_keys=True, indent=2) + "\n", encoding="utf-8")
        destination = output / (runtime + ".json")
        staged.replace(destination)
    print(f"Verified aggregate Maven consumer on {runtime}: {product.sha256}")
    return destination


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--candidate", type=Path, required=True, help="Repository layout containing the four assembled artifacts")
    parser.add_argument("--runtime", choices=sorted(RUNTIMES), required=True)
    parser.add_argument("--output", type=Path, required=True, help="Directory for the matching-host receipt")
    parser.add_argument("--version", required=True)
    arguments = parser.parse_args()
    consume(arguments.candidate, arguments.output, arguments.runtime, arguments.version)


if __name__ == "__main__":
    main()
