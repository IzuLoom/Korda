#!/usr/bin/env python3
"""Consume one SDK coordinate from an empty local repository on the current CPU."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import stat
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/consumer"))
from runtime_host import host_runtime, private_temp_root, windows_consent, windows_process_container

sys.path.insert(0, str(ROOT / "tests/consumer/java"))
from support import (argument_parser, candidate, compile_kotlin, digest, install, installed_jar,
                     java_tool, kotlin_command, materialize_project, maven, resolve, run, write_evidence)


def verify_cache(cache, product, runtime, relative, manifest_digest, expected_digest, stdout):
    root = cache / "izuloom/korda-mxc/v1" / product.version
    if {path.name for path in root.iterdir()} != {runtime}:
        raise AssertionError("Loader extracted an unselected native family")
    libraries = list((root / runtime).glob("*/" + relative))
    if len(libraries) != 1:
        raise AssertionError("Expected one selected native library in the cache")
    for path in [cache, *cache.rglob("*")]:
        status = path.lstat()
        if os.name == "nt":
            unsafe = status.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT
        else:
            unsafe = path.is_symlink() or status.st_uid != os.geteuid() or status.st_mode & 0o077
        if unsafe:
            raise AssertionError(f"Cache path has unsafe ownership or permissions: {path}")
    library = libraries[0]
    reported = [Path(line.removeprefix("MXC_LOADED_LIBRARY ")) for line in stdout.splitlines()
                if line.startswith("MXC_LOADED_LIBRARY ")]
    expected = root / runtime / manifest_digest / relative
    if reported != [expected] or library.resolve(strict=True) != expected:
        raise AssertionError("JVM did not load the verified library from its selected manifest cache")
    status = library.stat()
    actual = digest(library)
    if actual != expected_digest:
        raise AssertionError("Extracted native library differs from the installed Maven artifact")
    return status.st_dev, status.st_ino, status.st_mtime_ns, actual


def verified_aot_runtimes(receipt, product, runtime, relative, expected_digest):
    observed = receipt["loadedRuntimeByMode"]
    if receipt["jarSha256"] != product.sha256 or set(observed) != {"classpath", "jpms"}:
        raise AssertionError("Expected observations from both images of this exact candidate")
    for value in observed.values():
        if (value["runtimeId"], value["relativePath"], value["librarySha256"]) != (
                runtime, relative, expected_digest):
            raise AssertionError("Loaded Native Image library differs from the installed Maven artifact")
    return observed


def check_host_integration(directory, classpath, runtime, expected_digest):
    if runtime == "windows-x86_64":
        receipt = directory / "windows-integration.json"
        run([sys.executable, ROOT / "tests/integration/windows/consumer.py", "--classpath", classpath,
             "--library-sha256", expected_digest, "--output", directory / "windows-integration",
             "--evidence", receipt], timeout=120)
        return {"windowsIntegration": json.loads(receipt.read_text(encoding="utf-8"))}
    if runtime == "macos-aarch64":
        run([sys.executable, ROOT / "tests/integration/macos/consumer.py", "--classpath", classpath,
             "--library-sha256", expected_digest], timeout=120)
    return {}


def check_cold_and_warm(command, product, runtime, relative, manifest_digest, expected_digest):
    # The checkout can have group-writable ancestors. Start with a private,
    # empty extraction cache and reuse it in a second process.
    with tempfile.TemporaryDirectory(prefix=".korda-mxc-package-", dir=private_temp_root()) as temporary:
        cache = Path(temporary)
        if any(cache.iterdir()):
            raise AssertionError("Expected an empty cold runtime cache")
        environment = dict(os.environ, XDG_CACHE_HOME=str(cache))
        first = run(command, env=environment, capture=True, timeout=120)
        identity = verify_cache(cache, product, runtime, relative, manifest_digest, expected_digest, first)
        second = run(command, env=environment, capture=True, timeout=120)
        if first != second:
            raise AssertionError("Warm resource reuse changed the runtime cohort")
        if verify_cache(cache, product, runtime, relative, manifest_digest, expected_digest, second) != identity:
            raise AssertionError("Warm consumer replaced the verified library instead of reusing it")
    return first, {"runtimeId": runtime, "coldAndWarm": True, "relativePath": relative,
                   "librarySha256": identity[-1]}


def check_installed_jvm(directory, product, classpath, runtime, relative, manifest_digest, expected_digest):
    repository = directory / "repository"
    application = directory / "application"
    maven(application, repository, "compile")
    modular = directory / "module"
    shutil.copytree(application / "src", modular / "src")
    shutil.copyfile(application / "pom.xml", modular / "pom.xml")
    shutil.copyfile(ROOT / "tests/consumer/java/module-info.java", modular / "src/main/java/module-info.java")
    maven(modular, repository, "compile")
    executions = []
    for named, project in ((False, application), (True, modular)):
        permission = "io.github.izuloom.korda.mxc" if named else "ALL-UNNAMED"
        classes = classpath + os.pathsep + str(project / "target/classes")
        command = [java_tool("java"), "--enable-native-access=" + permission]
        command.extend(["--module-path", classes, "-m", "mxc.consumer/consumer.RuntimeSmoke"] if named else
                       ["-cp", classes, "consumer.RuntimeSmoke"])
        command.extend([product.version, product.sha256])
        first, observation = check_cold_and_warm(command, product, runtime, relative, manifest_digest, expected_digest)
        if "runtime=" + runtime not in first or "candidateSha256=" + product.sha256 not in first:
            raise AssertionError("Independent consumer did not execute the exact matching runtime")
        observation["mode"] = "JPMS" if named else "classpath"
        if runtime == "windows-x86_64":
            observation["processContainer"] = windows_process_container(first)
            observation["telemetryCallback"] = windows_consent(first)
        executions.append(observation)
    return executions


def prepare_kotlin(project, repository, product, classpath):
    materialize_project(ROOT / "tests/consumer/kotlin", project, product.version)
    kotlin_classpath = resolve(project, repository, product)
    if set(kotlin_classpath.split(os.pathsep)) != set(classpath.split(os.pathsep)):
        raise AssertionError("Java and Kotlin resolved different installed artifact cohorts")
    compiler, standard = kotlin_command(project, repository, kotlin_classpath)
    return project, compiler, kotlin_classpath, standard


def check_installed_kotlin(prepared, product, runtime, relative, manifest_digest, expected_digest):
    project, compiler, classpath, standard = prepared
    classes = compile_kotlin(project, compiler)
    command = [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
               os.pathsep.join([str(classes), classpath, standard]),
               "consumer.KotlinUsageKt", product.version, runtime, expected_digest]
    _, observation = check_cold_and_warm(command, product, runtime, relative, manifest_digest, expected_digest)
    return {"mode": "classpath", **observation}


def check_installed_aot(directory, installed, classpath):
    # The AOT probes consume the exact installed dependency closure, never reactor classes.
    script = """
import json
import sys
from pathlib import Path
sys.path.insert(0, 'tests/native-image')
from check import check_resources
output = Path(sys.argv[3])
receipt = check_resources(Path(sys.argv[1]), sys.argv[2], directory=output.parent / 'native-image')
output.write_text(json.dumps(receipt), encoding='utf-8')
"""
    aot_receipt = directory / "native-image-consumption.json"
    run([sys.executable, "-c", script, installed, classpath, aot_receipt])
    return json.loads(aot_receipt.read_text(encoding="utf-8"))


def check_installed_product(directory, product, runtime, relative, *, include_kotlin=False):
    repository = directory / "repository"
    application = directory / "application"
    materialize_project(ROOT / "tests/consumer/java", application, product.version)
    install(product, application, repository, attachments=True)
    classpath = resolve(application, repository, product)
    installed = installed_jar(repository, product)
    if digest(installed) != product.sha256:
        raise AssertionError("Cold repository changed the tested product bytes")
    prefix = "META-INF/korda-mxc/" + runtime + "/"
    with zipfile.ZipFile(installed) as archive:
        manifest_digest = hashlib.sha256(archive.read(prefix + "runtime.json")).hexdigest()
        with archive.open(prefix + relative) as library:
            expected_digest = hashlib.file_digest(library, "sha256").hexdigest()
    if include_kotlin:
        kotlin_tools = prepare_kotlin(directory / "kotlin", repository, product, classpath)

    # Each consumer has its own writable output and reads this installed cohort.
    with ThreadPoolExecutor(max_workers=4 if include_kotlin else 3) as workers:
        host_integration = workers.submit(check_host_integration, directory, classpath, runtime, expected_digest)
        jvm = workers.submit(check_installed_jvm, directory, product, classpath, runtime, relative,
                             manifest_digest, expected_digest)
        aot = workers.submit(check_installed_aot, directory, installed, classpath)
        checks = [host_integration, jvm, aot]
        if include_kotlin:
            kotlin = workers.submit(check_installed_kotlin, kotlin_tools, product, runtime, relative,
                                    manifest_digest, expected_digest)
            checks.append(kotlin)
        failures = [failure for check in checks if (failure := check.exception()) is not None]
        if failures:
            raise ExceptionGroup("Installed package consumer checks failed", failures)

    aot_runtimes = verified_aot_runtimes(aot.result(), product, runtime, relative, expected_digest)
    host = {"system": platform.system(), "cpu": platform.machine(), "kernel": platform.release()}
    if host["system"] == "Darwin":
        host["distribution"] = "macOS " + platform.mac_ver()[0]
    elif host["system"] == "Windows":
        host["distribution"] = platform.platform()
        host["version"] = platform.win32_ver()[1]
    else:
        host.update(distribution=platform.freedesktop_os_release().get("PRETTY_NAME"), libc=list(platform.libc_ver()))
    evidence = {"evidenceLevel": "matching_cpu_consumer_executed", "runtimeId": runtime,
                "host": host, "executions": jvm.result(), "nativeImageModes": ["classpath", "JPMS"],
                "nativeImageRuntimeByMode": aot_runtimes, "emptyMavenRepository": True,
                **host_integration.result()}
    if include_kotlin:
        evidence.update(kotlinExecution=kotlin.result(), nativeImageEvidence=aot.result(),
                        nativeRelativePath=relative, nativeSha256=expected_digest,
                        runtimeManifestSha256=manifest_digest)
    return evidence


def main():
    arguments = argument_parser(__doc__).parse_args()
    runtime, relative = host_runtime()
    output = ROOT / "target/package-consumer" / runtime
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="prepare-", dir=output) as preparation:
        product = candidate(arguments, Path(preparation))
        directory = Path(tempfile.mkdtemp(prefix=product.sha256[:12] + "-", dir=output))
        evidence = check_installed_product(directory, product, runtime, relative)
    receipt = Path(os.environ.get("MXC_PACKAGING_HOST_EVIDENCE", ROOT / "target/package-check/hosts")) / (runtime + ".json")
    receipt.parent.mkdir(parents=True, exist_ok=True)
    write_evidence(receipt, product, **evidence)
    print("Exact installed main JAR consumed on " + runtime + ": " + product.sha256)


if __name__ == "__main__":
    main()
