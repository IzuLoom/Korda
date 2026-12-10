#!/usr/bin/env python3
"""Exercise the real packaged loader and separately labelled negative fixtures."""

from __future__ import annotations

import hashlib
import fcntl
import json
import os
from pathlib import Path
import platform
import shutil
import select
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/api"))
from support import compile_tests, java_tool, run, sdk

MODULE = "io.github.izuloom.korda.mxc"
MAIN = "acceptance.loader.LoaderProbe"
PROBE = ROOT / "tests/loader/LoaderProbe.java"
DIRECTORY = ROOT / "target/loader-check"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def rewrite_jar(source, output, replacements=None, removed=()):
    replacements = replacements or {}
    with zipfile.ZipFile(source) as original, zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as target:
        for entry in original.infolist():
            if entry.filename not in removed:
                target.writestr(entry, replacements.get(entry.filename, original.read(entry)))


def environment(cache):
    cache.mkdir(parents=True, exist_ok=True, mode=0o700)
    return dict(os.environ, XDG_CACHE_HOME=str(cache))


def execute(arguments, *, env=None, success=True):
    result = subprocess.run(list(map(str, arguments)), cwd=ROOT, env=env, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120)
    if (result.returncode == 0) != success:
        raise AssertionError(f"Unexpected exit {result.returncode}: {arguments}\n{result.stdout}\n{result.stderr}")
    return result


def java(classes, jars, *arguments, cache, access=True, properties=(), main=MAIN):
    command = [java_tool("java"), "-ea", *(["--enable-native-access=ALL-UNNAMED"] if access else []),
               *properties, "-cp", os.pathsep.join(map(str, [classes, *jars])), main, *arguments]
    return execute(command, env=environment(cache))


def private_noexec(classes, jars, library_hash):
    unshare = shutil.which("unshare")
    if not unshare:
        print("No private noexec observation: unshare is unavailable; read-only cache rejection still runs")
        return False
    # Host uid 0 is unmapped in an unprivileged user namespace. Mount at
    # an empty top-level directory so the child sees its own uid on every
    # cache component. The caller's mount namespace is never modified.
    mountpoint = Path("/mnt")
    if not mountpoint.is_dir() or any(mountpoint.iterdir()):
        print("No private noexec observation: an empty /mnt mountpoint is unavailable")
        return False
    command = [unshare, "--user", "--map-root-user", "--mount", "--propagation", "private", "--",
               sys.executable, ROOT / "tests/loader/noexec.py", "--parent-namespace", os.readlink("/proc/self/ns/mnt"),
               "--cache", mountpoint, "--native-sha256", library_hash, "--",
               java_tool("java"), "-ea", "--enable-native-access=ALL-UNNAMED", "-cp",
               os.pathsep.join(map(str, [classes, *jars])), MAIN, "sticky", "RUNTIME_MISMATCH"]
    result = subprocess.run(list(map(str, command)), cwd=ROOT, capture_output=True, text=True, timeout=120)
    if result.returncode == 77 or (result.returncode and "unshare: unshare failed: Operation not permitted" in result.stderr):
        print("No private noexec observation: " + result.stderr.strip())
        return False
    if result.returncode or "Private noexec mapping refusal" not in result.stdout:
        raise AssertionError("Private noexec loader probe failed: " + result.stdout + result.stderr)
    print(result.stdout.strip())
    return True


def isolated_native_failure(jar, dependency_path, runtime, manifest, classes, directory, case):
    """A test-only compiled-trust cohort, never an accepted product distribution."""
    work = directory / case
    work.mkdir(parents=True, exist_ok=True)
    functions = [row["id"] for row in json.loads((ROOT / "eng/native/native-abi.json").read_text())["entries"]
                 if row["kind"] == "function" and row["required_in_linux_runtime"]]
    omitted = next(name for name in functions if name != "mxc_version") if case == "missing-symbol" else None
    # These stubs are only resolved; no fake process/backend function is executed.
    version = "fixture-wrong-version" if case == "wrong-native-version" else "1.1.0"
    native = f'const char *mxc_version(void) {{ return "{version}"; }}\n' + "\n".join(
        "void " + name + "(void) {}" for name in functions if name not in {"mxc_version", omitted})
    if case == "test-export":
        native += "\nvoid mxc_test_fake_sandbox_new(void) {}\n"
    (work / "fixture.c").write_text(native)
    run(["cc", "-shared", "-fPIC", "-o", work / "libmxc_ffi.so", work / "fixture.c"])
    library = (work / "libmxc_ffi.so").read_bytes()
    if case.startswith("elf-"):
        malformed = bytearray(library)
        if case == "elf-class":
            malformed[4] = 1
        else:
            malformed[18:20] = (183 if runtime == "linux-x86_64" else 62).to_bytes(2, "little")
        library = bytes(malformed)
    changed = json.loads(manifest)
    for entry in changed["files"]:
        if entry["path"] == "native/libmxc_ffi.so":
            entry["sha256"] = sha(library)
    changed_bytes = (json.dumps(changed, sort_keys=True, separators=(",", ":")) + "\n").encode()
    class_name = MODULE.replace(".", "/") + "/internal/loading/RuntimeExpectations.class"
    with zipfile.ZipFile(jar) as archive:
        compiled = archive.read(class_name)
    old_hash, new_hash = sha(manifest).encode("ascii"), sha(changed_bytes).encode("ascii")
    if compiled.count(old_hash) != 1:
        raise ValueError("Candidate compiled trust does not uniquely identify the selected original manifest")
    # Only this explicitly labelled negative fixture changes a fixed-size UTF-8
    # constant in the candidate's own class. It never borrows mutable producer
    # sources or changes any byte of the real candidate under test.
    fixture_trust = compiled.replace(old_hash, new_hash)
    output = work / "fixture-only.jar"
    prefix = "META-INF/korda-mxc/" + runtime + "/"
    rewrite_jar(jar, output, {prefix + "runtime.json": changed_bytes, prefix + "native/libmxc_ffi.so": library,
                             class_name: fixture_trust})
    if case == "control":
        java(classes, [output, *dependency_path], "load", cache=work / "cache")
        return
    step = {"missing-symbol": "missing a required ABI symbol", "test-export": "test-only ABI symbol",
            "wrong-native-version": "native version differs", "elf-machine": "ELF64", "elf-class": "ELF64"}[case]
    java(classes, [output, *dependency_path], "failure" if case.startswith("elf-") else "sticky",
         "RUNTIME_MISMATCH", step, cache=work / "cache")


def check(jar, classpath, *, aot=True):
    # An external bundle requires non-writable ancestors through the filesystem
    # root. A checkout may be group-writable or under /tmp.
    with tempfile.TemporaryDirectory(prefix=".korda-loader-", dir=Path.home()) as temporary:
        run_suite(jar, classpath, Path(temporary), aot=aot)


def run_suite(jar, classpath, private, *, aot):
    DIRECTORY.mkdir(parents=True, exist_ok=True)
    dependencies = [Path(item) for item in classpath.split(os.pathsep) if Path(item).resolve() != jar.resolve()]
    jars = [jar, *dependencies]
    classes = DIRECTORY / "classes"
    compile_tests([PROBE, ROOT / "tests/loader/LoaderDefinitions.java", ROOT / "tests/loader/LoaderInterrupted.java"], classpath, classes)
    cpu = {"amd64": "x86_64", "arm64": "aarch64"}.get(platform.machine().lower(), platform.machine().lower())
    if cpu not in {"x86_64", "aarch64"}:
        raise FileNotFoundError("Loader execution requires a matching Linux CPU")
    runtime = "linux-" + cpu
    prefix = "META-INF/korda-mxc/" + runtime + "/"
    with zipfile.ZipFile(jar) as archive:
        original = archive.read(prefix + "runtime.json")
        manifest = json.loads(original)
        for target in ("linux-x86_64", "linux-aarch64"):
            raw = archive.read("META-INF/korda-mxc/" + target + "/runtime.json")
            for entry in json.loads(raw)["files"]:
                if sha(archive.read("META-INF/korda-mxc/" + target + "/" + entry["path"])) != entry["sha256"]:
                    raise AssertionError("Packaged native file differs from its manifest")
    # Every test run uses a new cache; no existing globally loaded library can hide missing bytes.
    cache = private / "cache"
    first = java(classes, jars, "load", cache=cache)
    if "LOADED " + runtime not in first.stdout:
        raise AssertionError("Real runtime was not loaded from its matching packaged family")
    java(classes, jars, "concurrent", cache=cache)
    command = [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
               os.pathsep.join(map(str, [classes, *jars])), MAIN, "load"]
    race_cache = cache.parent / (cache.name + "-process-race")
    processes = [subprocess.Popen(command, env=environment(race_cache), cwd=ROOT, text=True,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE) for _ in range(6)]
    for process in processes:
        output, errors = process.communicate(timeout=120)
        if process.returncode or "LOADED " + runtime not in output:
            raise AssertionError("Concurrent initial process load failed: " + output + errors)
    java(classes, jars, "failure", "NATIVE_ACCESS_DENIED", cache=cache, access=False)
    java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, properties=["-Dos.name=OtherOS"])
    java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, properties=["-Dos.arch=unsupported-cpu"])
    java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, access=False, properties=["-Dos.name=OtherOS"])
    for mode in ("claim-malformed", "claim-object", "claim-replaced"):
        java(classes, jars, mode, cache=cache)
    java(classes, jars, *map(str, jars), cache=private / "cold-definitions", main="acceptance.loader.LoaderDefinitions")

    interrupted_cache = private / "interrupted"
    lock_root = interrupted_cache / "izuloom/korda-mxc/v1" / manifest["sdkVersion"] / runtime
    current = interrupted_cache
    current.mkdir(mode=0o700)
    for part in lock_root.relative_to(interrupted_cache).parts:
        current = current / part
        current.mkdir(mode=0o700)
    # An abandoned private staging directory must never be mistaken for a final entry.
    orphan = lock_root / ".extract-interrupted"
    orphan.mkdir(mode=0o700)
    (orphan / "partial.so").write_bytes(b"incomplete")
    lockfile = lock_root / (sha(original) + ".lock")
    descriptor = os.open(lockfile, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.lockf(descriptor, fcntl.LOCK_EX)
        command = [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
                   os.pathsep.join(map(str, [classes, *jars])), "acceptance.loader.LoaderInterrupted"]
        process = subprocess.Popen(command, env=environment(interrupted_cache), cwd=ROOT,
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        readable, _, _ = select.select([process.stdout], [], [], 35)
        if not readable:
            process.kill()
            _, errors = process.communicate(timeout=10)
            raise AssertionError("Timed out waiting for interrupted extraction handshake: " + errors)
        handshake = process.stdout.readline().strip()
        fcntl.lockf(descriptor, fcntl.LOCK_UN)
        output, errors = process.communicate("released\n", timeout=120)
        if handshake != "INTERRUPTED_BEFORE_NATIVE_LOAD" or process.returncode or "PRELOAD_RETRY_PASSED" not in output:
            raise AssertionError("Interrupted extraction/retry failed: " + handshake + output + errors)
        if not orphan.exists(): raise AssertionError("Loader deleted another extraction owner's staging directory")
    finally:
        os.close(descriptor)

    mutations = DIRECTORY / "negative-fixtures"
    mutations.mkdir(exist_ok=True)
    cases = {
        "manifest-tamper": ({prefix + "runtime.json": original + b" "}, (), "RUNTIME_MISMATCH"),
        "missing-family": ({}, (prefix + "runtime.json",), "RUNTIME_NOT_FOUND"),
    }
    with zipfile.ZipFile(jar) as archive:
        modified = bytearray(archive.read(prefix + "native/libmxc_ffi.so"))
    modified[0] ^= 1
    rewritten = json.loads(original)
    for entry in rewritten["files"]:
        if entry["path"] == "native/libmxc_ffi.so": entry["sha256"] = sha(modified)
    cases["file-tamper"] = ({prefix + "native/libmxc_ffi.so": modified}, (), "RUNTIME_MISMATCH")
    cases["rewritten-untrusted-manifest"] = ({prefix + "native/libmxc_ffi.so": modified,
        prefix + "runtime.json": json.dumps(rewritten).encode(), "META-INF/korda-mxc/expected-runtimes.json": b"{}"}, (), "RUNTIME_MISMATCH")
    for name, (changes, removed, code) in cases.items():
        output = mutations / (name + ".jar")
        rewrite_jar(jar, output, changes, removed)
        java(classes, [output, *dependencies], "failure", code, cache=cache)
    with zipfile.ZipFile(mutations / "manifest-from-another.jar", "w") as shadow:
        shadow.writestr(prefix + "runtime.json", original)
    java(classes, [mutations / "missing-family.jar", mutations / "manifest-from-another.jar", *dependencies],
         "failure", "RUNTIME_NOT_FOUND", cache=cache)
    audit_shadow = mutations / "untrusted-audit.jar"
    rewrite_jar(jar, audit_shadow, {"META-INF/korda-mxc/expected-runtimes.json": b"{}"})
    java(classes, [audit_shadow, *dependencies], "load", cache=cache)
    for identical in (True, False):
        shadow = mutations / ("identical-shadow.jar" if identical else "conflicting-shadow.jar")
        with zipfile.ZipFile(shadow, "w") as archive:
            archive.writestr(prefix + "runtime.json", original if identical else original + b" ")
        java(classes, [*jars, shadow], *(["load"] if identical else ["failure", "RUNTIME_MISMATCH"]), cache=cache)

    entry = cache / "izuloom/korda-mxc/v1" / manifest["sdkVersion"] / runtime / sha(original)
    library = entry / "native/libmxc_ffi.so"
    original_library = library.read_bytes()
    library.chmod(0o600); library.write_bytes(modified); library.chmod(0o400)
    java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=cache)
    library.chmod(0o600); library.write_bytes(original_library); library.chmod(0o400)
    external = private / "external-bundle"
    if external.exists(): shutil.rmtree(external)
    shutil.copytree(entry, external)
    java(classes, jars, "external", str(external.resolve()), cache=cache)
    library.chmod(0o440)
    java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=cache)
    library.chmod(0o400)
    symlink_cache = private / "symlink-cache"
    if symlink_cache.is_symlink(): symlink_cache.unlink()
    symlink_cache.symlink_to(cache, target_is_directory=True)
    java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=symlink_cache)
    fixture_cases = ["control", "missing-symbol", "test-export", "wrong-native-version", "elf-class", "elf-machine"]
    for case in fixture_cases:
        isolated_native_failure(jar, dependencies, runtime, original, classes, private, case)

    module_classes = DIRECTORY / "module"
    run([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "--module-path", classpath,
         "-d", module_classes, ROOT / "tests/loader/module-info.java", PROBE])
    module_path = os.pathsep.join(map(str, [module_classes, *jars]))
    execute([java_tool("java"), "--enable-native-access=" + MODULE, "--module-path", module_path,
             "-m", "korda.mxc.loader.probe/" + MAIN, "load"], env=environment(cache))
    execute([java_tool("java"), "--module-path", module_path,
             "-m", "korda.mxc.loader.probe/" + MAIN, "failure", "NATIVE_ACCESS_DENIED"], env=environment(cache))

    minimum_space = sum(item.stat().st_size + 4096 for item in entry.rglob("*")) + 1024 * 1024
    roots = [Path("/dev/shm"), Path("/run/lock")]
    if os.environ.get("MXC_TEST_NOEXEC_ROOT"):
        roots.insert(0, Path(os.environ["MXC_TEST_NOEXEC_ROOT"]))
    noexec = next((p for p in roots if p.is_absolute() and p.is_dir() and os.access(p, os.W_OK)
                   and os.statvfs(p).f_flag & os.ST_NOEXEC and shutil.disk_usage(p).free >= minimum_space), None)
    noexec_tested = noexec is not None
    if noexec_tested:
        with tempfile.TemporaryDirectory(prefix="mxc-loader-", dir=noexec) as temporary:
            java(classes, jars, "sticky", "RUNTIME_MISMATCH", cache=Path(temporary))
            libraries = list(Path(temporary).rglob("libmxc_ffi.so"))
            if len(libraries) != 1 or sha(libraries[0].read_bytes()) != sha(original_library):
                raise AssertionError("The noexec test must refuse the real verified library")
    else:
        noexec_tested = private_noexec(classes, jars, sha(original_library))
    readonly = private / "readonly"
    readonly.mkdir(mode=0o500)
    try:
        java(classes, jars, "failure", "IO_ERROR", cache=readonly)
    finally:
        readonly.chmod(0o700)
    if aot:
        # This passes only on genuine resource-backed native loading; compilation alone is insufficient.
        image = DIRECTORY / "classpath-loader"
        run([java_tool("native-image"), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
             "--enable-native-access=ALL-UNNAMED", "-cp", os.pathsep.join(map(str, [classes, *jars])), MAIN, image])
        execute([image, "load"], env=environment(private / "aot-cache"))
    print(json.dumps({"suite": "loader", "jarSha256": sha(jar.read_bytes()), "runtimeId": runtime,
                      "nativeVersion": "1.1.0", "classpath": True, "jpms": True,
                      "readonly": True, "noexec": noexec_tested, "interruptedExtraction": True,
                      "nativeImage": aot, "fixtureLabels": fixture_cases}, sort_keys=True))
    if not noexec_tested:
        raise FileNotFoundError("The noexec mapping test requires a writable noexec mount or private mount capability")


def main():
    try:
        jar, classpath = sdk()
        check(jar, classpath)
        return 0
    except FileNotFoundError as error:
        print("BLOCKED loader: " + str(error), file=sys.stderr); return 2


if __name__ == "__main__":
    raise SystemExit(main())
