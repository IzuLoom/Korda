#!/usr/bin/env python3
"""Run real candidate-JAR runtime suites; controlled native fixtures are separately labelled."""

from __future__ import annotations

import argparse
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import platform
import re
import resource
import shlex
import signal
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
# Each entry names only the tests this check executes. The optional suffix selects
# a mechanism within a suite, keeping all registration static for Native Image.
SUITES = {
    "ownership": ["lifetime/LifetimeSuite", "lifetime/NativeOwnershipSuite", "lifetime/SandboxLeaseSuite",
                  "lifetime/SandboxAllocationSuite", "lifetime/ReleaseFailureSuite"],
    "errors": ["errors/ErrorSuite"],
    "native-allocation": ["errors/NativeAllocationSuite"],
    "platform": ["platform/PlatformSuite"],
    "telemetry": ["diagnostics/TelemetrySuite", "diagnostics/ConsentFixtureSuite"],
    "container": ["container/ContainerSuite"],
    "process": ["process/ProcessSuite"],
    "streams": ["io/IoSuite", "io/BackendIoSuite"],
    "async": ["lifetime/LifetimeSuite", "async/AsyncSuite"],
    "pty": ["pty/PtySuite"],
    "policy": ["policy/PolicySuite"],
    "io-mechanisms": ["io/IoSuite"],
    "io-allocation-failure": ["io/IoSuite#allocationFailure"],
    "io-dual-output-pressure": ["io/IoSuite#doubleOutputPressure"],
    "callback-mechanisms": ["diagnostics/ConsentFixtureSuite"],
    "policy-mechanisms": ["policy/PolicySuite#mechanisms"],
    "lifecycle-errors": ["container/ContainerSuite#unsupported"],
    "release-failure": ["lifetime/ReleaseFailureSuite"],
}
BACKEND_SUITES = {"container", "process", "streams", "async", "pty", "policy"}
# Each backend suite still exercises these exact mechanisms when hosted namespace
# preflight has excluded every registered backend for the suite.
HOST_INDEPENDENT = {
    "container": ["container/ContainerSuite#unsupported"],
    "process": ["lifetime/NativeOwnershipSuite"],
    "streams": ["io/IoSuite"],
    "async": ["lifetime/LifetimeSuite", "async/AsyncSuite#mechanisms"],
    "pty": ["pty/PtySuite#validateSizes"],
    "policy": ["policy/PolicySuite#mechanisms"],
}
MAIN = "io.github.izuloom.korda.mxc.tests.RuntimeSuite"
FIXTURES = {
    "NativeLifetimeFixture": ("lifetime/lifetime_fixture.c", "MXC_TEST_LIFETIME_FIXTURE",
        [("void*", []), ("int", ["void*", "void*"]), ("int", ["void*"]), ("void", ["void*"])]),
    "NativeAllocationSuite": ("errors/allocation_fixture.c", "MXC_TEST_ALLOCATION_FIXTURE",
        [("void*", []), ("void", ["void*"]), ("int", [])]),
    "IoSuite": ("io/pipe_fixture.c", "MXC_TEST_IO_FIXTURE",
        [("void*", ["int", "long", "int", "void*"]), ("int", ["void*"]), ("void", ["void*"]),
         ("int", ["int"]), ("int", [])]),
    "ConsentFixtureSuite": ("diagnostics/consent_fixture.c", "MXC_TEST_CONSENT_FIXTURE",
        [("int", ["void*", "void*", "void*", "int"])]),
    "ReleaseFailureSuite": (None, None, [("void", ["void*"])]),
}


def suite_inputs(name, entries=None):
    calls = []
    files = {ROOT / "tests/lifetime/TestSupport.java"}
    for entry in SUITES[name] if entries is None else entries:
        source, _, method = entry.partition("#")
        path = ROOT / "tests" / (source + ".java")
        package = re.search(r"^package ([\w.]+);", path.read_text(), re.MULTILINE).group(1)
        files.add(path)
        calls.append(f"{package}.{path.stem}.{method + '()' if method else 'main(args)'};")
    if name in BACKEND_SUITES or name in ("policy-mechanisms", "lifecycle-errors"):
        files.add(ROOT / "tests/process/BackendSupport.java")
    if name in ("ownership", "async"):
        files.add(ROOT / "tests/lifetime/NativeLifetimeFixture.java")
    return sorted(files), calls


def launcher(output, name, calls):
    body = "\n".join(calls)
    if name in BACKEND_SUITES:
        body = ("try {\n" + body + "\n} catch (BackendSupport.BackendUnavailable unavailable) {\n"
                'System.err.println("BLOCKED actual SDK backend capability: " + unavailable.getMessage());\n'
                "System.exit(2);\n}")
    source = output / "RuntimeSuite.java"
    source.write_text("package io.github.izuloom.korda.mxc.tests;\n"
                      "public final class RuntimeSuite {\npublic static void main(String[] args) throws Throwable {\n"
                      + body + "\n}\n}\n")
    return source


def execute(command, *, environment=None, timeout=300):
    print("+ " + shlex.join(map(str, command)), flush=True)
    return subprocess.run(list(map(str, command)), cwd=ROOT, env=environment, check=True, timeout=timeout)


def support_module():
    spec = importlib.util.spec_from_file_location("mxc_runtime_build_support", ROOT / "tests/api/support.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fixtures(output, sources):
    environment = dict(os.environ)
    signatures = set()
    inputs = {path.stem for path in sources}
    for key, (source, variable, descriptors) in FIXTURES.items():
        if key not in inputs:
            continue
        signatures.update((result, tuple(arguments)) for result, arguments in descriptors)
        if source is None:
            continue
        target = output / (Path(source).stem + ".so")
        if not target.is_file():
            execute(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-fPIC", "-shared", "-pthread",
                     ROOT / "tests" / source, "-o", target])
        environment[variable] = str(target)
    if "IoSuite" in inputs:
        probe = output / "posix-probe"
        if not probe.is_file():
            execute(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", ROOT / "tests/io/posix_probe.c", "-o", probe])
        execute([probe])
    directory = output / "fixture-configuration"
    directory.mkdir(exist_ok=True)
    (directory / "reachability-metadata.json").write_text(json.dumps({"foreign": {"downcalls": [
        {"returnType": result, "parameterTypes": list(parameters)} for result, parameters in sorted(signatures)
    ]}}, indent=2) + "\n")
    return environment, directory


def backend_precondition(profile):
    if profile == "bubblewrap":
        required = ["bwrap"]
    elif profile in ("lxc-unprivileged", "lxc-privileged"):
        required = ["lxc-create", "lxc-start", "lxc-attach", "lxc-stop", "lxc-destroy"]
        expected_root = profile == "lxc-privileged"
        if (os.geteuid() == 0) != expected_root:
            return f"{profile} needs {'a privileged' if expected_root else 'an unprivileged'} execution identity; actual euid={os.geteuid()}"
    else:
        return f"Unknown backend profile: {profile}"
    missing = [command for command in required if not shutil.which(command)]
    return "Missing backend tools: " + ", ".join(missing) if missing else None


def queue_growth_diagnostic(report):
    if not report.startswith("Fatal error: reporting due to java.lang.OutOfMemoryError"):
        return False
    failing = re.search(r"^Stacktrace for the failing thread[^\n]*:\n(.+?)(?:\n[ \t]*\n|\Z)",
                        report, re.MULTILINE | re.DOTALL)
    return bool(failing and re.search(r"(?:slowPathNewArrayLikeObject|slowNewArrayLikeObject).*?"
                                      r"\.StreamEndpoint\.grow\(.*?\.StreamEndpoint\.writableForRead\(.*?\.IoEngine\.read\(",
                                      failing.group(1), re.DOTALL))


def observe_double_output(command, environment, output):
    for attempt in range(1, 151):
        with subprocess.Popen(command, cwd=ROOT, env=environment, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True) as process:
            try:
                console, _ = process.communicate(timeout=30)
            except subprocess.TimeoutExpired:
                process.send_signal(signal.SIGQUIT)
                try:
                    console, _ = process.communicate(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    console, _ = process.communicate()
                trace = output / "dual-output-thread-dump.txt"
                trace.write_text(console)
                print(f"FAILED dual-output control: process {attempt} stalled; thread dump at {trace}", flush=True)
                return 1
        if process.returncode or "Dual-output process completed its cleanup and public telemetry query" not in console:
            print(f"FAILED dual-output control on process {attempt}: {console[-2000:]}", flush=True)
            return 1
    print("All 150 fresh processes completed. The previously observed stall did not occur in this run.", flush=True)
    return 0


def run_suite(name, *, native_image=False, backend=None):
    support = support_module()
    jar, classpath = support.sdk()
    fingerprint = hashlib.sha256(jar.read_bytes()).hexdigest()
    registered = ["lxc-unprivileged", "lxc-privileged"]
    if name != "container":
        registered.insert(0, "bubblewrap")
    selection = os.environ.get("MXC_CI_BACKEND_PROFILES")
    profiles = [backend] if backend else registered if selection is None else json.loads(selection)
    independent = False
    if name in BACKEND_SUITES and not backend and selection is not None:
        if not isinstance(profiles, list) or any(profile not in ("bubblewrap", "lxc-unprivileged", "lxc-privileged") for profile in profiles):
            raise ValueError("Invalid parent backend selection for runtime suite " + name)
        # A package-wide AOT run can legitimately select Bubblewrap alone, while
        # its container sub-suite specifically needs an LXC profile.
        profiles = [profile for profile in registered if profile in profiles]
        if os.environ.get("MXC_CI_VALIDATION_PROFILE") == "hosted-linux-integration":
            deferred = json.loads(os.environ.get("MXC_CI_DEFERRED_PROFILES", "{}"))
            if any(profile in deferred for profile in profiles):
                raise ValueError("A hosted backend is simultaneously selected and deferred")
            for profile in registered:
                if profile not in profiles:
                    if not isinstance(deferred.get(profile), str) or not deferred[profile].strip():
                        raise ValueError("Missing hosted prerequisite for " + name + "/" + profile)
                    print(f"DEFERRED {name} {profile} real-backend cases: {deferred[profile]}", flush=True)
            independent = not profiles
        elif not profiles:
            print("BLOCKED runtime suite has no applicable selected backend: " + name, file=sys.stderr)
            return 2
    sources, calls = suite_inputs(name, HOST_INDEPENDENT[name] if independent else None)
    fixtures_used = {path.stem for path in sources} & FIXTURES.keys()
    inputs = [Path(__file__), *sources]
    inputs.extend(ROOT / "tests" / FIXTURES[key][0] for key in sorted(fixtures_used) if FIXTURES[key][0])
    if "IoSuite" in fixtures_used:
        inputs.append(ROOT / "tests/io/posix_probe.c")
    source_digest = hashlib.sha256(b"".join(path.read_bytes() for path in inputs)).hexdigest()[:16]
    variant = name + "-host-independent" if independent else name
    output = ROOT / "target/tests/runtime" / fingerprint / variant / source_digest
    output.mkdir(parents=True, exist_ok=True)
    with (output / "build.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        marker = output / "compiled.txt"
        if not marker.is_file():
            support.compile_tests([*sources, launcher(output, name, calls)], classpath, output / "classes")
            marker.write_text("compiled\n")
        environment, configuration = fixtures(output, sources)
    # Another check may install these identical bytes in a disposable repository.
    # Reuse immutable compiled classes, never its mutable dependency locations.
    full_classpath = os.pathsep.join([str(output / "classes"), classpath])
    print(json.dumps({"candidateJar": str(jar), "candidateSha256": fingerprint, "suite": name,
                      "mode": "native-image" if native_image else "jvm", "cpu": platform.machine(),
                      "kernel": platform.release(), "libc": platform.libc_ver()}, sort_keys=True), flush=True)
    heap_limits = {"io-allocation-failure": "-Xmx14m", "ownership": "-Xmx32m", "native-allocation": "-Xmx32m",
                   "io-dual-output-pressure": "-Xmx32m"}
    heap = [heap_limits[name]] if name in heap_limits else []
    if name == "io-dual-output-pressure" and not native_image:
        raise ValueError("The documented dual-output observation requires --native-image")
    if native_image:
        binary = output / "runtime-suite"
        with (output / "image.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if not binary.is_file():
                runtime_classes = []
                for path in sources:
                    if path.stem in fixtures_used:
                        package = re.search(r"^package ([\w.]+);", path.read_text(), re.MULTILINE).group(1)
                        runtime_classes.append(package + "." + path.stem)
                monitoring = ["--enable-monitoring=threaddump"] if name == "io-dual-output-pressure" else []
                execute([support.java_tool("native-image"), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g", *monitoring,
                         "--enable-native-access=ALL-UNNAMED", "-H:ConfigurationFileDirectories=" + str(configuration),
                         *(["--initialize-at-run-time=" + ",".join(runtime_classes)] if runtime_classes else []),
                         "-cp", full_classpath, MAIN, binary], timeout=1800)
        command = [binary, *heap, name]
        if name == "io-allocation-failure":
            # Observe the first failed allocation's real VM stack in a separate process.
            # Successful recovery is checked below without the fatal diagnostic flag.
            diagnostic = subprocess.run([binary, *heap, "-XX:+ReportFatalErrorOnOutOfMemoryError", name],
                                        cwd=output, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, timeout=60, preexec_fn=lambda: resource.setrlimit(resource.RLIMIT_CORE, (0, 0)))
            if diagnostic.returncode == 0 or not queue_growth_diagnostic(diagnostic.stdout):
                raise AssertionError("Unexpected allocation failure site or diagnostic status: " + diagnostic.stdout[-1800:])
            print("Native Image observed the first allocation failure in StreamEndpoint.grow during real pipe input", flush=True)
    else:
        command = [support.java_tool("java"), *heap,
                   "--enable-native-access=ALL-UNNAMED", "-cp", full_classpath, MAIN, name]
    if name == "io-dual-output-pressure":
        return observe_double_output(command, environment, output)
    if name not in BACKEND_SUITES or independent:
        execute(command, environment=environment)
        return 0
    if name == "pty":
        reader, writer = os.pipe()
        with os.fdopen(reader, "rb") as pipe, os.fdopen(writer, "wb"):
            capacity = fcntl.fcntl(pipe, fcntl.F_GETPIPE_SZ)
        # Upstream creates the bridge with pipe2 and leaves the capacity unchanged.
        # A user over the Linux pipe soft limit can temporarily receive a smaller pipe.
        burst = 2 * max(capacity, 16 * os.sysconf("SC_PAGE_SIZE"))
        environment["MXC_TEST_PTY_BURST_BYTES"] = str(burst)
        print(f"Host default anonymous pipe capacity: {capacity} bytes; PTY burst: {burst} bytes", flush=True)
    blocked = []
    for profile in profiles:
        reason = backend_precondition(profile)
        if reason:
            blocked.append(f"{profile}: {reason}")
            continue
        try:
            execute(command, environment=dict(environment, MXC_TEST_BACKEND=profile), timeout=600)
        except subprocess.CalledProcessError as failure:
            if failure.returncode != 2:
                raise
            # The test process printed its concrete capability blocker. Keep exercising
            # the other profiles and preserve a blocked aggregate exit status.
            blocked.append(f"{profile}: candidate reported an unavailable backend capability")
    if blocked:
        for reason in blocked:
            print("BLOCKED actual SDK backend evidence: " + reason, file=sys.stderr, flush=True)
        return 2
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", required=True, choices=SUITES)
    parser.add_argument("--native-image", action="store_true")
    parser.add_argument("--backend", choices=("bubblewrap", "lxc-unprivileged", "lxc-privileged"),
                        help="Explicit single-environment measurement; the full check still requires its other profiles")
    arguments = parser.parse_args()
    try:
        return run_suite(arguments.suite, native_image=arguments.native_image, backend=arguments.backend)
    except FileNotFoundError as failure:
        print("BLOCKED runtime suite: " + str(failure), file=sys.stderr)
        return 2
    except subprocess.CalledProcessError as failure:
        # A backend child reporting an unavailable capability was handled in
        # its profile loop. A compiler, assembler or other build tool can also
        # exit 2, which is a build failure and has no backend evidence.
        print("FAILED runtime suite: " + str(failure), file=sys.stderr)
        return 1
    except subprocess.TimeoutExpired as failure:
        print("FAILED runtime suite: " + str(failure), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
