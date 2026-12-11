#!/usr/bin/env python3
"""Exercise the real packaged loader and separately labelled negative fixtures."""

from __future__ import annotations

import csv
import hashlib
import json
import os
import re
import stat
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor, TimeoutError

if os.name == "nt":
    import msvcrt
else:
    import fcntl

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/consumer"))
from runtime_host import host_runtime, private_temp_root

sys.path.insert(0, str(ROOT / "tests/api"))
from support import compile_tests, java_tool, native_executable, run, sdk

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


def java(classes, jars, *arguments, cache, access=True, properties=(), main=MAIN, launcher=()):
    command = [*launcher, java_tool("java"), "-ea", *(["--enable-native-access=ALL-UNNAMED"] if access else []),
               *properties, "-cp", os.pathsep.join(map(str, [classes, *jars])), main, *arguments]
    return execute(command, env=environment(cache))


def check_readonly(classes, jars, cache):
    # CAP_DAC_OVERRIDE can bypass the fixture's 0500 mode. Retain read/search
    # permissions for the existing classpath and drop only the write bypass.
    # Ordinary users and roots without that capability need no launcher.
    if platform.system() == "Darwin":
        return java(classes, jars, "readonly", "IO_ERROR", cache=cache)
    if os.name == "nt":
        sid = next(csv.reader([execute(["whoami", "/user", "/fo", "csv", "/nh"]).stdout.strip()]))[1]
        execute(["icacls", cache, "/deny", "*" + sid + ":(WD,AD)"])
        try:
            return java(classes, jars, "readonly", "IO_ERROR", cache=cache)
        finally:
            execute(["icacls", cache, "/remove:d", "*" + sid])
    effective = next(line.split()[1] for line in Path("/proc/self/status").read_text().splitlines()
                     if line.startswith("CapEff:"))
    launcher = ["setpriv", "--bounding-set=-dac_override", "--"] if int(effective, 16) & (1 << 1) else []
    return java(classes, jars, "readonly", "IO_ERROR", cache=cache, launcher=launcher)


def noexec_directories(minimum_space):
    roots = [Path(value) for key in ("MXC_TEST_NOEXEC_ROOT", "XDG_RUNTIME_DIR", "TMPDIR")
             if (value := os.environ.get(key))]
    roots.extend([Path("/dev/shm"), Path("/run/user") / str(os.geteuid()), Path("/run/lock")])
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        fields = line.split()
        if "noexec" in fields[5].split(","):
            roots.append(Path(re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), fields[4])))
    for root in dict.fromkeys(roots):
        try:
            if not (root.is_absolute() and root.is_dir() and os.access(root, os.W_OK | os.X_OK)
                    and os.statvfs(root).f_flag & os.ST_NOEXEC and shutil.disk_usage(root).free >= minimum_space):
                continue
            # Only a cache parent the loader can trust reaches the mapping assertion.
            for item in (root, *root.parents):
                info = item.lstat()
                if (not stat.S_ISDIR(info.st_mode) or info.st_uid not in (0, os.geteuid())
                        or info.st_mode & 0o022 and not (info.st_uid == 0 and info.st_mode & stat.S_ISVTX)):
                    break
            else:
                yield root
        except (FileNotFoundError, PermissionError):
            continue


def namespace_failure(result):
    if "NOEXEC_MOUNT_READY" in result.stdout:
        return None
    for line in result.stderr.splitlines():
        if result.returncode == 77:
            for category in ("permission", "unsupported"):
                if line.startswith(f"BLOCKED noexec mount {category}:"):
                    return category
        if result.returncode == 1:
            setting = re.fullmatch(
                r"unshare: (?:unshare failed|(?:write failed|failed to (?:open|write)) "
                r"/proc/self/(?:uid_map|gid_map|setgroups)|cannot change root filesystem propagation): (.+)", line)
            if setting:
                if setting[1] in ("Operation not permitted", "Permission denied"):
                    return "permission"
                if setting[1] in ("Function not implemented", "Operation not supported"):
                    return "unsupported"
    return None


def private_noexec(classes, jars, library_hash):
    unshare = shutil.which("unshare")
    if not unshare:
        return {"status": "blocked", "category": "tool", "reason": "unshare executable unavailable"}
    # Host uid 0 is unmapped in an unprivileged user namespace. Mount at
    # an empty top-level directory so the child sees its own uid on every
    # cache component. The caller's mount namespace is never modified.
    mountpoint = Path("/mnt")
    if not mountpoint.is_dir() or any(mountpoint.iterdir()):
        return {"status": "blocked", "category": "fixture", "reason": "empty private namespace mountpoint /mnt unavailable"}
    command = [unshare, "--user", "--map-root-user", "--mount", "--propagation", "private", "--",
               sys.executable, ROOT / "tests/loader/noexec.py", "--parent-namespace", os.readlink("/proc/self/ns/mnt"),
               "--cache", mountpoint, "--native-sha256", library_hash, "--",
               java_tool("java"), "-ea", "--enable-native-access=ALL-UNNAMED", "-cp",
               os.pathsep.join(map(str, [classes, *jars])), MAIN, "sticky", "RUNTIME_MISMATCH"]
    result = subprocess.run(list(map(str, command)), cwd=ROOT, env=dict(os.environ, LC_ALL="C"),
                            capture_output=True, text=True, timeout=120)
    if category := namespace_failure(result):
        return {"status": "blocked", "category": category, "reason": result.stderr.strip()}
    if result.returncode or "Private noexec mapping refusal" not in result.stdout:
        raise AssertionError("Private noexec loader probe failed: " + result.stdout + result.stderr)
    print(result.stdout.strip())
    return {"status": "passed", "method": "private namespace tmpfs"}


def check_noexec(classes, jars, library_hash, minimum_space):
    failures = []
    for destination in noexec_directories(minimum_space):
        try:
            temporary = tempfile.TemporaryDirectory(prefix="mxc-loader-", dir=destination)
        except OSError as failure:
            failures.append(f"{destination}: {failure}")
            continue
        with temporary as path:
            cache = Path(path)
            java(classes, jars, "sticky", "RUNTIME_MISMATCH", cache=cache)
            libraries = list(cache.rglob("libmxc_ffi.so"))
            if len(libraries) != 1 or sha(libraries[0].read_bytes()) != library_hash:
                raise AssertionError("The noexec test must refuse to map the real verified library")
        return {"status": "passed", "method": "existing noexec filesystem", "mountDirectory": str(destination)}
    result = private_noexec(classes, jars, library_hash)
    if result["status"] == "blocked":
        result.update(behavior="mapping the verified Linux library from a noexec cache",
                      existingMounts=failures or ["No suitable writable trusted noexec directory with enough space"],
                      retest="Provide a writable noexec cache parent or permit a private user/mount namespace")
    return result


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
    with tempfile.TemporaryDirectory(prefix=".korda-loader-", dir=private_temp_root()) as temporary:
        run_suite(jar, classpath, Path(temporary), aot=aot)


def control_lock(descriptor, locked):
    if os.name == "nt":
        os.lseek(descriptor, 0, os.SEEK_SET)
        msvcrt.locking(descriptor, msvcrt.LK_NBLCK if locked else msvcrt.LK_UNLCK, 1)
    else:
        fcntl.lockf(descriptor, fcntl.LOCK_EX if locked else fcntl.LOCK_UN)


def interrupted_extraction(classes, jars, private, manifest, original, *, windows):
    cache = private / "interrupted"
    lock_root = cache / "izuloom/korda-mxc/v1" / manifest["sdkVersion"] / manifest["runtimeId"]
    if windows:
        # Create the tree with the loader's own Windows owner DACLs before
        # holding its verified cross-process lock during a new JVM's load.
        java(classes, jars, "load", cache=cache)
    else:
        current = cache
        current.mkdir(mode=0o700)
        for part in lock_root.relative_to(cache).parts:
            current = current / part
            current.mkdir(mode=0o700)
    orphan = lock_root / ".extract-interrupted"
    orphan.mkdir(mode=0o700)
    (orphan / "partial").write_bytes(b"incomplete")
    lockfile = lock_root / (sha(original) + ".lock")
    descriptor = os.open(lockfile, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        control_lock(descriptor, True)
        command = [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
                   os.pathsep.join(map(str, [classes, *jars])), "acceptance.loader.LoaderInterrupted"]
        with subprocess.Popen(command, env=environment(cache), cwd=ROOT, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as process:
            with ThreadPoolExecutor(max_workers=1) as pool:
                reading = pool.submit(process.stdout.readline)
                try:
                    handshake = reading.result(timeout=35).strip()
                except TimeoutError:
                    process.kill()
                    reading.result(timeout=10)
                    _, errors = process.communicate(timeout=10)
                    raise AssertionError("Timed out waiting for interrupted extraction handshake: " + errors)
            control_lock(descriptor, False)
            try:
                output, errors = process.communicate("released\n", timeout=120)
            except subprocess.TimeoutExpired:
                process.kill()
                process.communicate()
                raise
            if handshake != "INTERRUPTED_BEFORE_NATIVE_LOAD" or process.returncode or "PRELOAD_RETRY_PASSED" not in output:
                raise AssertionError("Interrupted extraction/retry failed: " + handshake + output + errors)
        if not orphan.exists():
            raise AssertionError("Loader deleted another extraction owner's staging directory")
    finally:
        os.close(descriptor)


def run_suite(jar, classpath, private, *, aot):
    DIRECTORY.mkdir(parents=True, exist_ok=True)
    dependencies = [Path(item) for item in classpath.split(os.pathsep) if Path(item).resolve() != jar.resolve()]
    jars = [jar, *dependencies]
    classes = DIRECTORY / "classes"
    compile_tests([PROBE, ROOT / "tests/loader/LoaderDefinitions.java", ROOT / "tests/loader/LoaderInterrupted.java"], classpath, classes)
    runtime, relative = host_runtime()
    macos = runtime == "macos-aarch64"
    windows = runtime == "windows-x86_64"
    prefix = "META-INF/korda-mxc/" + runtime + "/"
    with zipfile.ZipFile(jar) as archive:
        original = archive.read(prefix + "runtime.json")
        manifest = json.loads(original)
        families = json.loads(archive.read("META-INF/korda-mxc/expected-runtimes.json"))["runtimes"]
        if runtime not in families:
            raise AssertionError("Candidate lacks a required host runtime")
        for target in families:
            raw = archive.read("META-INF/korda-mxc/" + target + "/runtime.json")
            for entry in json.loads(raw)["files"]:
                if sha(archive.read("META-INF/korda-mxc/" + target + "/" + entry["path"])) != entry["sha256"]:
                    raise AssertionError("Packaged native file differs from its manifest")
    # Every test run uses a new cache; no existing globally loaded library can hide missing bytes.
    cache = private / "cache"
    first = java(classes, jars, "load", cache=cache)
    if "LOADED " + runtime not in first.stdout:
        raise AssertionError("Real runtime was not loaded from its matching packaged family")
    java(classes, jars, "concurrent", cache=private / "concurrent-threads")
    command = [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
               os.pathsep.join(map(str, [classes, *jars])), MAIN, "load"]
    race_cache = cache.parent / (cache.name + "-process-race")
    processes = [subprocess.Popen(command, env=environment(race_cache), cwd=ROOT, text=True,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE) for _ in range(6)]
    for process in processes:
        output, errors = process.communicate(timeout=120)
        if process.returncode or "LOADED " + runtime not in output:
            raise AssertionError("Concurrent initial process load failed: " + output + errors)
    published = list(race_cache.rglob(Path(relative).name))
    if len(published) != 1 or sha(published[0].read_bytes()) != next(
            entry["sha256"] for entry in manifest["files"] if entry["path"] == relative):
        raise AssertionError("Racing JVMs must publish exactly one verified library")
    if macos:
        java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, properties=["-Dos.version=10.0"])
    if windows:
        java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, properties=["-Dos.version=6.3"])
    java(classes, jars, "failure", "NATIVE_ACCESS_DENIED", cache=cache, access=False)
    java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, properties=["-Dos.name=OtherOS"])
    java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, properties=["-Dos.arch=unsupported-cpu"])
    java(classes, jars, "failure", "UNSUPPORTED_PLATFORM", cache=cache, access=False, properties=["-Dos.name=OtherOS"])
    for mode in ("claim-malformed", "claim-object", "claim-replaced"):
        java(classes, jars, mode, cache=cache)
    java(classes, jars, *map(str, jars), cache=private / "cold-definitions", main="acceptance.loader.LoaderDefinitions")

    interrupted_extraction(classes, jars, private, manifest, original, windows=windows)

    mutations = DIRECTORY / "negative-fixtures"
    mutations.mkdir(exist_ok=True)
    cases = {
        "manifest-tamper": ({prefix + "runtime.json": original + b" "}, (), "RUNTIME_MISMATCH"),
        "missing-family": ({}, (prefix + "runtime.json",), "RUNTIME_NOT_FOUND"),
    }
    with zipfile.ZipFile(jar) as archive:
        modified = bytearray(archive.read(prefix + relative))
    modified[0] ^= 1
    rewritten = json.loads(original)
    for entry in rewritten["files"]:
        if entry["path"] == relative: entry["sha256"] = sha(modified)
    cases["file-tamper"] = ({prefix + relative: modified}, (), "RUNTIME_MISMATCH")
    cases["rewritten-untrusted-manifest"] = ({prefix + relative: modified,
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
    library = entry / relative
    original_library = library.read_bytes()
    external = private / "external-bundle"
    shutil.copytree(entry, external)
    java(classes, jars, "external", str(external.resolve()), cache=cache)
    if windows:
        # Mutate the bytes of an explicitly private test copy and restore its
        # original ACL before checking the digest rejection.
        bad_bytes = private / "modified-library"
        bad_bytes.write_bytes(modified)
        java(classes, jars, "fixture-write", str(library), str(bad_bytes), cache=cache)
        java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=cache)
        bad_bytes.write_bytes(original_library)
        java(classes, jars, "fixture-write", str(library), str(bad_bytes), cache=cache)
    else:
        library.chmod(0o600); library.write_bytes(modified); library.chmod(0o400)
        java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=cache)
        library.chmod(0o600); library.write_bytes(original_library); library.chmod(0o440)
        java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=cache)
        library.chmod(0o400)
    symlink_cache = private / "symlink-cache"
    if windows:
        execute(["cmd.exe", "/d", "/c", "mklink", "/J", symlink_cache, cache])
        try:
            java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=symlink_cache)
        finally:
            symlink_cache.rmdir()
    else:
        symlink_cache.symlink_to(cache, target_is_directory=True)
        java(classes, jars, "failure", "RUNTIME_MISMATCH", cache=symlink_cache)
    fixture_cases = (["control", "missing-symbol", "test-export", "wrong-native-version",
                      "elf-class", "elf-machine"] if not (macos or windows) else [])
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
    noexec = ({"status": "linux-only"} if macos or windows else
              check_noexec(classes, jars, sha(original_library), minimum_space))
    if (noexec["status"] == "blocked" and noexec["category"] == "permission"
            and os.environ.get("MXC_CI_VALIDATION_PROFILE") == "hosted-linux-integration"):
        noexec["status"] = "deferred"
    readonly = private / "readonly"
    readonly.mkdir(mode=0o500)
    try:
        check_readonly(classes, jars, readonly)
    finally:
        readonly.chmod(0o700)
    if aot:
        # This passes only on genuine resource-backed native loading; compilation alone is insufficient.
        image = DIRECTORY / "classpath-loader"
        run([java_tool("native-image"), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
             "--enable-native-access=ALL-UNNAMED", "-cp", os.pathsep.join(map(str, [classes, *jars])), MAIN, image])
        execute([native_executable(image), "load"], env=environment(private / "aot-cache"))
    print(json.dumps({"suite": "loader", "jarSha256": sha(jar.read_bytes()), "runtimeId": runtime,
                      "nativeVersion": "1.1.0", "classpath": True, "jpms": True,
                      "readonly": True, "noexec": noexec["status"] == "passed", "noexecFixture": noexec, "interruptedExtraction": True,
                      "nativeImage": aot, "fixtureLabels": fixture_cases}, sort_keys=True))
    if noexec["status"] == "blocked":
        raise FileNotFoundError("Noexec mapping only: " + noexec["reason"] + ". " + noexec["retest"])


def main():
    try:
        if platform.system() == "Linux":
            run([sys.executable, ROOT / "tests/loader/test_noexec.py"])
        jar, classpath = sdk()
        check(jar, classpath)
        return 0
    except FileNotFoundError as error:
        print("BLOCKED loader: " + str(error), file=sys.stderr); return 2


if __name__ == "__main__":
    raise SystemExit(main())
