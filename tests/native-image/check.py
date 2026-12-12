#!/usr/bin/env python3
"""Build and run paired-resource classpath/JPMS images from one exact SDK JAR."""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/consumer"))
from runtime_host import host_runtime, private_temp_root, windows_consent, windows_process_container

sys.path.insert(0, str(ROOT / "tests/api"))
from support import compile_tests, java_tool, run, sdk
from eng.build.commands import native_executable

MODULE = "io.github.izuloom.korda.mxc"
MAIN = "acceptance.aot.AotProbe"
META = "META-INF/native-image/io.github.izuloom.korda/mxc/"
DIRECTORY = ROOT / "target/native-image-check"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def reviewed_inventory():
    """Use the reviewed source inputs even in a fresh candidate-only checkout."""
    spec = importlib.util.spec_from_file_location("aot_abi_inventory", ROOT / "eng/generate/abi/generate.py")
    generator = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(generator)
    abi, _ = generator.canonical_abi(generator.ABI)
    return generator.descriptors(abi)


def metadata(jar, inventory):
    with zipfile.ZipFile(jar) as archive:
        config = json.loads(archive.read(META + "reachability-metadata.json"))
        properties = archive.read(META + "native-image.properties").decode()
        resources = {name for name in archive.namelist() if not name.endswith("/") and
                     (name.startswith("META-INF/korda-mxc/") or name.startswith("META-INF/licenses/")
                      or name in {"META-INF/LICENSE", "META-INF/NOTICE"})}
        pairs = [(entry.get("module"), entry["glob"]) for entry in config["resources"]]
        expected = {(mode, path) for path in resources for mode in (None, MODULE)}
        if len(pairs) != len(set(pairs)) or set(pairs) != expected:
            raise AssertionError("Every exact packaged runtime/notice path needs one unnamed and one named registration")
        if "--enable-native-access" in properties or "EnableFallbackCompilation" in properties:
            raise AssertionError("Dependency defaults override application permission or optimizer safety")
        if "--initialize-at-run-time=" not in properties or "internal.loading" not in properties:
            raise AssertionError("Native state must initialize at image runtime")
        canonical = lambda value: json.dumps(value, sort_keys=True, separators=(",", ":"))
        required = {canonical(value) for value in inventory["foreign"]["downcalls"]}
        actual = {canonical(value) for value in config["foreign"]["downcalls"]}
        callback = {"class": MODULE + ".internal.diagnostics.TelemetryAdapter", "method": "present",
                    **inventory["consentCallback"]}
        if (required != actual or len(actual) != len(config["foreign"]["downcalls"])
                or config["foreign"]["directUpcalls"] != [callback]):
            raise AssertionError("Finite MXC and host I/O options or the consent trampoline are missing")
        dynamic = []
        totals = {}
        for runtime in json.loads(archive.read("META-INF/korda-mxc/expected-runtimes.json"))["runtimes"]:
            prefix = "META-INF/korda-mxc/" + runtime + "/"
            totals[runtime] = sum(len(archive.read(path)) for path in resources if path.startswith(prefix))
        for path in sorted(resources):
            dynamic.extend([path, sha(archive.read(path))])
        return config, dynamic, totals


def invoke(command, environment, *, expected_success=True):
    completed = subprocess.run(list(map(str, command)), cwd=ROOT, env=environment,
                               text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if (completed.returncode == 0) != expected_success:
        raise AssertionError(f"Unexpected command exit {completed.returncode}: {command}\n{completed.stdout}\n{completed.stderr}")
    return completed


def check_resources(jar, classpath, *, directory=DIRECTORY):
    directory.mkdir(parents=True, exist_ok=True)
    inventory = reviewed_inventory()
    config, dynamic, totals = metadata(jar, inventory)
    original_digest = sha(jar.read_bytes())
    dependencies = [item for item in classpath.split(os.pathsep) if Path(item).resolve() != jar.resolve()]
    sources = [ROOT / "tests/native-image/AotProbe.java",
               ROOT / "tests/consumer/java/src/main/java/consumer/RuntimeSmoke.java"]
    cp_classes, modules = directory / "classpath", directory / "module"
    compile_tests([*sources, ROOT / "tests/native-image/AbiFamilies.java"], classpath, cp_classes)
    run([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "--module-path", classpath,
         "-d", modules, ROOT / "tests/native-image/module-info.java", *sources])
    with (tempfile.TemporaryDirectory(prefix="images-", dir=directory) as work,
          tempfile.TemporaryDirectory(prefix=".korda-aot-", dir=private_temp_root()) as caches):
        evidence = build_images(jar, classpath, dependencies, cp_classes, modules,
                                config, dynamic, totals, original_digest, Path(work), Path(caches), inventory)
    (directory / "resource-evidence.json").write_text(json.dumps(evidence, sort_keys=True, indent=2) + "\n")
    print(json.dumps(evidence, sort_keys=True))
    return evidence


def loaded_runtime(jar, cache, stdout):
    rows = [line.split(" ", 2) for line in stdout.splitlines() if line.startswith("REAL_SDK ")]
    if len(rows) != 1 or len(rows[0]) != 3:
        raise AssertionError("Native Image must identify exactly one loaded SDK library")
    _, reported_runtime, location = rows[0]
    runtime, relative = host_runtime()
    if reported_runtime != runtime:
        raise AssertionError("Loaded Native Image runtime family differs from the host")
    prefix = "META-INF/korda-mxc/" + runtime + "/"
    with zipfile.ZipFile(jar) as archive:
        raw = archive.read(prefix + "runtime.json")
        manifest = json.loads(raw)
        with archive.open(prefix + relative) as source:
            packaged = hashlib.file_digest(source, "sha256").hexdigest()
    version = manifest["sdkVersion"]
    if manifest["runtimeId"] != runtime or Path(version).name != version or version in ("", ".", ".."):
        raise AssertionError("Invalid native cohort in the candidate")
    expected = cache.resolve(strict=True) / "izuloom/korda-mxc/v1" / version / runtime / sha(raw) / relative
    path = Path(location)
    if path != expected or path.resolve(strict=True) != expected or not path.is_file():
        raise AssertionError("Native Image loaded a library outside its selected fresh cache cohort")
    with path.open("rb") as source:
        actual = hashlib.file_digest(source, "sha256").hexdigest()
    if actual != packaged:
        raise AssertionError("Actually loaded Native Image library differs from the candidate JAR")
    observation = {"runtimeId": runtime, "relativePath": relative, "librarySha256": actual}
    if runtime == "windows-x86_64":
        observation["processContainer"] = windows_process_container(stdout)
        observation["telemetryCallback"] = windows_consent(stdout)
    return observation


def build_images(jar, classpath, dependencies, cp_classes, modules, config, dynamic, totals, original_digest,
                 work, caches, inventory):
    native = [java_tool("native-image"), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g"]
    hashes = work / "resource-hashes.txt"
    hashes.write_text("\n".join(dynamic) + "\n", encoding="utf-8", newline="\n")

    def build_consumer(mode):
        image = work / (mode + "-consumer")
        build_cache = caches / (mode + "-build-cache")
        environment = dict(os.environ, XDG_CACHE_HOME=str(build_cache))
        if mode == "classpath":
            arguments = ["--enable-native-access=ALL-UNNAMED", "-cp", os.pathsep.join([str(cp_classes), classpath]), MAIN, str(image)]
        else:
            arguments = ["--enable-native-access=" + MODULE, "--module-path", os.pathsep.join([str(modules), classpath]),
                         "-m", "korda.mxc.aot.probe/" + MAIN, str(image)]
        run_command = [*native, *arguments]
        # Keep native-image output visible for toolchain diagnosis.
        subprocess.run(run_command, cwd=ROOT, env=environment, check=True)
        if (build_cache / "izuloom").exists():
            raise AssertionError("SDK runtime extraction occurred during Native Image construction")
        cache = caches / (mode + "-runtime-cache")
        if cache.exists():
            raise AssertionError("Native Image validation requires a fresh runtime cache")
        executable = native_executable(image)
        execution = invoke([executable, "load", hashes], dict(os.environ, XDG_CACHE_HOME=str(cache)))
        runtime = loaded_runtime(jar, cache, execution.stdout)
        if "DYNAMIC_RESOURCE_HASHES_PASSED" not in execution.stdout:
            raise AssertionError("Native executable did not run resource-backed SDK calls")
        print(execution.stdout, end="")
        return mode, executable.stat().st_size, runtime

    with ThreadPoolExecutor(max_workers=2) as workers:
        consumers = [workers.submit(build_consumer, mode) for mode in ("classpath", "jpms")]
        abi = workers.submit(check_abi_families, native, classpath, cp_classes, work, caches, inventory)
        named_resource_negative = workers.submit(check_missing_registration, native, jar, modules,
                                                 dependencies, config, dynamic, work)
        checks = [*consumers, abi, named_resource_negative]
        failures = [failure for check in checks if (failure := check.exception()) is not None]
        if failures:
            raise ExceptionGroup("Native Image probes failed", failures)

    sizes = {}
    loaded = {}
    for consumer in consumers:
        mode, size, runtime = consumer.result()
        sizes[mode] = size
        loaded[mode] = runtime
    if sha(jar.read_bytes()) != original_digest:
        raise AssertionError("Candidate JAR changed during acceptance")
    return {"jarSha256": original_digest, "resourcesPerMode": len(dynamic) // 2,
            "resourceBytesByRuntime": totals, "executableBytes": sizes, "loadedRuntimeByMode": loaded,
            "classpath": "real-sdk-passed", "jpms": "real-sdk-passed",
            "executedMxcDescriptorFamilies": abi.result(),
            "missingNamedRegistration": "compiled-then-runtime-lookup-failed"}


def check_abi_families(native, classpath, cp_classes, work, caches, inventory):
    # This internal probe calls every reviewed MXC descriptor on the real library.
    abi_image = work / "abi-families"
    subprocess.run([*native, "--enable-native-access=ALL-UNNAMED", "-cp",
                    os.pathsep.join([str(cp_classes), classpath]), "acceptance.aot.AbiFamilies", abi_image],
                   cwd=ROOT, check=True)
    result = invoke([native_executable(abi_image)], dict(os.environ, XDG_CACHE_HOME=str(caches / "abi-cache")))
    executed = result.stdout.splitlines()
    shapes = {json.dumps(value, sort_keys=True) for value in inventory["functions"].values()}
    observed = {json.dumps(inventory["functions"][line], sort_keys=True) for line in executed if line in inventory["functions"]}
    if observed != shapes or len(observed) != 15:
        raise AssertionError("Native Image did not execute every required MXC downcall descriptor")
    windows_exports = {"mxc_probe_request_json", "mxc_probe_request_json_with_error"}
    if host_runtime()[0] == "windows-x86_64" and not windows_exports.issubset(executed):
        raise AssertionError("Native Image did not execute both Windows-specific MXC exports")
    return len(observed)


def check_missing_registration(native, jar, modules, dependencies, config, dynamic, work):
    # Intentionally malformed test-only product: remove just the named resource entries.
    # The dynamic path arrives from an external file, after analysis has completed.
    broken = work / "negative-fixture.jar"
    malformed = dict(config, resources=[entry for entry in config["resources"] if "module" not in entry])
    with zipfile.ZipFile(jar) as source_jar, zipfile.ZipFile(broken, "w", zipfile.ZIP_DEFLATED) as output:
        for entry in source_jar.infolist():
            value = json.dumps(malformed).encode() if entry.filename == META + "reachability-metadata.json" else source_jar.read(entry)
            output.writestr(entry, value)
    negative = work / "jpms-missing-named-resource"
    subprocess.run([*native, "--enable-native-access=" + MODULE, "--module-path",
                    os.pathsep.join(map(str, [modules, broken, *dependencies])), "-m", "korda.mxc.aot.probe/" + MAIN, negative],
                   cwd=ROOT, check=True)
    target = next(path for path in dynamic[::2] if path.endswith("/runtime.json"))
    target_hash = dynamic[dynamic.index(target) + 1]
    negative_hashes = work / "negative-resource-hash.txt"
    negative_hashes.write_text(target + "\n" + target_hash + "\n", encoding="utf-8", newline="\n")
    failure = invoke([native_executable(negative), "resources", negative_hashes], os.environ.copy(), expected_success=False)
    if "MISSING_DYNAMIC_SDK_RESOURCE " + target not in failure.stderr:
        raise AssertionError("Named-resource negative failed for an unrelated reason: " + failure.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--resources-only", action="store_true", help="Run the labelled resource/native-loading subgate only")
    arguments = parser.parse_args()
    jar, classpath = sdk()
    check_resources(jar, classpath)
    if not arguments.resources_only:
        environment = dict(os.environ, MXC_CANDIDATE_JAR=str(jar))
        outcomes = {}
        for suite in ("ownership", "errors", "native-allocation", "telemetry", "io-mechanisms",
                      "io-allocation-failure", "streams", "async", "pty", "process", "container", "policy"):
            outcomes[suite] = subprocess.run([sys.executable, ROOT / "tests/lifetime/run_suite.py", "--suite",
                                              suite, "--native-image"], cwd=ROOT, env=environment).returncode
        outcomes["dev"] = subprocess.run([sys.executable, ROOT / "tests/dev/check.py"], cwd=ROOT, env=environment).returncode
        print(json.dumps({"aotSuites": outcomes}, sort_keys=True))
        if any(result not in {0, 2} for result in outcomes.values()):
            return 1
        if 2 in outcomes.values():
            return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
