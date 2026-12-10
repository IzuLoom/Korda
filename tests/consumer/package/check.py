#!/usr/bin/env python3
"""Consume one SDK coordinate from an empty local repository on the current CPU."""

from __future__ import annotations

import os
from pathlib import Path
import platform
import shutil
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/consumer/java"))
from support import (argument_parser, candidate, digest, install, java_tool,
                     materialize_project, maven, reset, resolve, run, write_evidence)


def verify_cache(cache, product, runtime):
    root = cache / "izuloom/korda-mxc/v1" / product.version
    if {path.name for path in root.iterdir()} != {runtime}:
        raise AssertionError("Loader extracted an unselected native family")
    libraries = list((root / runtime).glob("*/native/libmxc_ffi.so"))
    if len(libraries) != 1:
        raise AssertionError("Expected one selected native library in the cache")
    for path in [cache, *cache.rglob("*")]:
        status = path.lstat()
        if path.is_symlink() or status.st_uid != os.geteuid() or status.st_mode & 0o077:
            raise AssertionError(f"Cache path has unsafe ownership or permissions: {path}")
    library = libraries[0]
    status = library.stat()
    return status.st_dev, status.st_ino, status.st_mtime_ns, digest(library)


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
            identity = verify_cache(cache, product, runtime)
            # No network belongs to the loader; warm reuse runs the same installed classpath directly.
            second = run(command, env=environment, capture=True, timeout=120)
            if first != second: raise AssertionError("Warm resource reuse changed the runtime cohort")
            if verify_cache(cache, product, runtime) != identity:
                raise AssertionError("Warm consumer replaced the verified library instead of reusing it")
        executions.append({"mode": "JPMS" if named else "classpath", "runtimeId": runtime, "coldAndWarm": True})
    installed = next(Path(item) for item in classpath.split(os.pathsep) if Path(item).name == product.jar.name)
    if digest(installed) != product.sha256: raise AssertionError("Cold repository changed the tested product bytes")
    # The AOT probes consume the exact installed dependency closure, never reactor classes.
    script = ("import sys;from pathlib import Path;sys.path.insert(0,'tests/native-image');"
              "from check import check_resources;check_resources(Path(sys.argv[1]),sys.argv[2])")
    run([sys.executable, "-c", script, installed, classpath])
    output = Path(os.environ.get("MXC_PACKAGING_HOST_EVIDENCE", ROOT / "target/package-check/hosts")) / (runtime + ".json")
    output.parent.mkdir(parents=True, exist_ok=True)
    write_evidence(output, product, evidenceLevel="matching_cpu_consumer_executed", runtimeId=runtime,
                   host={"distribution": platform.freedesktop_os_release().get("PRETTY_NAME"), "system": platform.system(), "cpu": platform.machine(), "kernel": platform.release(),
                         "libc": list(platform.libc_ver())}, executions=executions,
                   nativeImageModes=["classpath", "JPMS"], emptyMavenRepository=True)
    print("Exact installed main JAR consumed on " + runtime + ": " + product.sha256)


if __name__ == "__main__":
    main()
