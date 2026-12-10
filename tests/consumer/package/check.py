#!/usr/bin/env python3
"""Consume one SDK coordinate from an empty local repository on the current CPU."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/consumer/java"))
from support import (argument_parser, candidate, digest, install, java_tool,
                     materialize_project, maven, reset, resolve, run, write_evidence)


NATIVE_LIBRARY = "native/libmxc_ffi.so"


def verify_cache(cache, product, runtime, manifest_digest, expected_digest, stdout):
    root = cache / "izuloom/korda-mxc/v1" / product.version
    if {path.name for path in root.iterdir()} != {runtime}:
        raise AssertionError("Loader extracted an unselected native family")
    libraries = list((root / runtime).glob("*/" + NATIVE_LIBRARY))
    if len(libraries) != 1:
        raise AssertionError("Expected one selected native library in the cache")
    for path in [cache, *cache.rglob("*")]:
        status = path.lstat()
        if path.is_symlink() or status.st_uid != os.geteuid() or status.st_mode & 0o077:
            raise AssertionError(f"Cache path has unsafe ownership or permissions: {path}")
    library = libraries[0]
    reported = [line.removeprefix("MXC_LOADED_LIBRARY ") for line in stdout.splitlines()
                if line.startswith("MXC_LOADED_LIBRARY ")]
    expected = root / runtime / manifest_digest / NATIVE_LIBRARY
    if reported != [str(expected)] or library.resolve(strict=True) != expected:
        raise AssertionError("JVM did not load the verified library from its selected manifest cache")
    status = library.stat()
    actual = digest(library)
    if actual != expected_digest:
        raise AssertionError("Extracted native library differs from the installed Maven artifact")
    return status.st_dev, status.st_ino, status.st_mtime_ns, actual


def verified_aot_runtimes(receipt, product, runtime, expected_digest):
    observed = receipt["loadedRuntimeByMode"]
    if receipt["jarSha256"] != product.sha256 or set(observed) != {"classpath", "jpms"}:
        raise AssertionError("Expected observations from both images of this exact candidate")
    for value in observed.values():
        if (value["runtimeId"], value["relativePath"], value["librarySha256"]) != (
                runtime, NATIVE_LIBRARY, expected_digest):
            raise AssertionError("Loaded Native Image library differs from the installed Maven artifact")
    return observed


def main():
    arguments = argument_parser(__doc__).parse_args()
    cpu = {"amd64": "x86_64", "arm64": "aarch64"}.get(platform.machine().lower(), platform.machine().lower())
    if platform.system() != "Linux" or cpu not in {"x86_64", "aarch64"}:
        raise RuntimeError("A real matching GNU/Linux CPU is required for this consumption lane")
    runtime = "linux-" + cpu
    directory = ROOT / "target/package-consumer" / runtime
    reset(directory)
    product = candidate(arguments, directory)
    repository = directory / "repository"
    application = directory / "application"
    materialize_project(ROOT / "tests/consumer/java", application, product.version)
    install(product, application, repository)
    classpath = resolve(application, repository, product)
    installed = next(Path(item) for item in classpath.split(os.pathsep) if Path(item).name == product.jar.name)
    if digest(installed) != product.sha256:
        raise AssertionError("Cold repository changed the tested product bytes")
    prefix = "META-INF/korda-mxc/" + runtime + "/"
    with zipfile.ZipFile(installed) as archive:
        manifest_digest = hashlib.sha256(archive.read(prefix + "runtime.json")).hexdigest()
        with archive.open(prefix + NATIVE_LIBRARY) as library:
            expected_digest = hashlib.file_digest(library, "sha256").hexdigest()
    maven(application, repository, "compile")
    modular = directory / "module"
    shutil.copytree(application / "src", modular / "src")
    shutil.copyfile(application / "pom.xml", modular / "pom.xml")
    shutil.copyfile(ROOT / "tests/consumer/java/module-info.java", modular / "src/main/java/module-info.java")
    maven(modular, repository, "compile")
    executions = []
    for named, project in ((False, application), (True, modular)):
        # A source checkout may legitimately be group-writable. Use an empty,
        # privately owned cache outside it for each independent consumer mode.
        with tempfile.TemporaryDirectory(prefix=".korda-mxc-package-", dir=Path.home()) as temporary:
            cache = Path(temporary)
            if any(cache.iterdir()):
                raise AssertionError("Expected an empty cold runtime cache")
            environment = dict(os.environ, XDG_CACHE_HOME=str(cache))
            permission = "io.github.izuloom.korda.mxc" if named else "ALL-UNNAMED"
            command = [java_tool("java"), "--enable-native-access=" + permission]
            command.extend(["--module-path", classpath + os.pathsep + str(project / "target/classes"),
                            "-m", "mxc.consumer/consumer.RuntimeSmoke"] if named else
                           ["-cp", classpath + os.pathsep + str(project / "target/classes"), "consumer.RuntimeSmoke"])
            command.extend([product.version, product.sha256])
            first = run(command, env=environment, capture=True, timeout=120)
            if "runtime=" + runtime not in first or "candidateSha256=" + product.sha256 not in first:
                raise AssertionError("Independent consumer did not execute the exact matching runtime")
            identity = verify_cache(cache, product, runtime, manifest_digest, expected_digest, first)
            # No network belongs to the loader; warm reuse runs the same installed classpath directly.
            second = run(command, env=environment, capture=True, timeout=120)
            if first != second: raise AssertionError("Warm resource reuse changed the runtime cohort")
            if verify_cache(cache, product, runtime, manifest_digest, expected_digest, second) != identity:
                raise AssertionError("Warm consumer replaced the verified library instead of reusing it")
        executions.append({"mode": "JPMS" if named else "classpath", "runtimeId": runtime, "coldAndWarm": True,
                           "relativePath": NATIVE_LIBRARY, "librarySha256": identity[-1]})
    # The AOT probes consume the exact installed dependency closure, never reactor classes.
    script = """
import json
import sys
from pathlib import Path
sys.path.insert(0, 'tests/native-image')
from check import check_resources
receipt = check_resources(Path(sys.argv[1]), sys.argv[2])
Path(sys.argv[3]).write_text(json.dumps(receipt), encoding='utf-8')
"""
    aot_receipt = directory / "native-image-consumption.json"
    run([sys.executable, "-c", script, installed, classpath, aot_receipt])
    aot_runtimes = verified_aot_runtimes(json.loads(aot_receipt.read_text()), product, runtime, expected_digest)
    output = Path(os.environ.get("MXC_PACKAGING_HOST_EVIDENCE", ROOT / "target/package-check/hosts")) / (runtime + ".json")
    output.parent.mkdir(parents=True, exist_ok=True)
    write_evidence(output, product, evidenceLevel="matching_cpu_consumer_executed", runtimeId=runtime,
                   host={"distribution": platform.freedesktop_os_release().get("PRETTY_NAME"), "system": platform.system(), "cpu": platform.machine(), "kernel": platform.release(),
                         "libc": list(platform.libc_ver())}, executions=executions,
                   nativeImageModes=["classpath", "JPMS"], nativeImageRuntimeByMode=aot_runtimes, emptyMavenRepository=True)
    print("Exact installed main JAR consumed on " + runtime + ": " + product.sha256)


if __name__ == "__main__":
    main()
