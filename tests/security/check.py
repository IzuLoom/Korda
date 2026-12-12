#!/usr/bin/env python3
"""Run the packaged SDK's loading, filesystem policy and no-fallback controls."""
import argparse
from contextlib import contextmanager
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile
import filesystem_volume
import mounted_publications
import published_file
import unix_endpoint
from controls import filesystem_controls, hosted_ui_preflight, missing_readonly_target, network_controls, sibling_visibility, ui_controls

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
from eng.build.check_task import BACKENDS, CHECKS
from eng.release.products import unique_keys
MAIN = "acceptance.security.SecurityProbe"
MARKER = "korda-mxc-public-security-control\n"
ELF_ERROR = "Native library is not the expected little-endian ELF64 shared object"
LOADER_FIXTURES = {
    "control": ("load", ""),
    "missing-symbol": ("sticky", "MXC runtime is missing a required ABI symbol: mxc_run_json"),
    "test-export": ("sticky", "MXC production runtime exposes a test-only ABI symbol: mxc_test_fake_sandbox_new"),
    "wrong-native-version": ("sticky", "MXC native version differs from the compiled cohort"),
    "elf-class": ("failure", ELF_ERROR),
    "elf-machine": ("failure", ELF_ERROR),
}
spec = importlib.util.spec_from_file_location("mxc_security_linux", ROOT / "tests/integration/linux/check.py")
linux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(linux)
support = linux.support


def run(command, env, *, timeout=180, pass_fds=()):
    result = subprocess.run(list(map(str, command)), cwd=ROOT, env=env, text=True, capture_output=True,
                            timeout=timeout, pass_fds=pass_fds)
    if result.returncode:
        raise RuntimeError(f"Security probe exited {result.returncode}: {result.stderr[-2200:]} {result.stdout[-300:]}")
    return result.stdout


def damaged_jar(original, output, entry):
    with zipfile.ZipFile(original) as source, zipfile.ZipFile(output, "w") as dest:
        for info in source.infolist():
            content = source.read(info)
            if info.filename == entry:
                # The substitute is inert data. Java must reject its digest before loading it.
                content = b"corrupted MXC test resource" if entry.endswith(".so") else content + b" "
            dest.writestr(info, content)
        if entry not in source.namelist():
            raise AssertionError("Selected packaged runtime resource was missing")


def launcher(mode, tools, jar, dependencies, classes, output, sources):
    classpath = os.pathsep.join([str(classes), str(jar), *dependencies])
    if mode == "jvm":
        return [tools.java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp", classpath, MAIN]
    return [linux.native_image(tools.java_tool("native-image"), sources, jar, classpath, output,
                               main_class=MAIN, name="security")]


class UnavailableFixture(Exception):
    """A specific environment control could not be established."""


@contextmanager
def profile_fixture(profile):
    fixture = linux.profile_fixture(profile, Path("/usr/bin/true"))
    try:
        pair = fixture.__enter__()
    except FileNotFoundError as error:
        if profile == "lxc-unprivileged" and str(error) == (
                "LXC tests need the configured subordinate root UID and setfacl for their private fixtures"):
            raise UnavailableFixture(str(error)) from error
        raise
    try:
        yield pair
    finally:
        fixture.__exit__(None, None, None)


def unavailable_command(profile, command, env, work):
    if profile != "bubblewrap":
        empty = work / "empty-path"
        empty.mkdir()
        return command, dict(env, PATH=str(empty))
    wrappers = []
    if shutil.which("systemd-run"):
        wrappers.append(["systemd-run", "--user", "--wait", "--pipe", "--collect", "--quiet",
                         "--property=RestrictNamespaces=yes", "--setenv=XDG_CACHE_HOME=" + env["XDG_CACHE_HOME"],
                         "--setenv=TMPDIR=" + env["TMPDIR"], "--"])
    if shutil.which("bwrap"):
        # Keep the candidate readable and this test's private cache and marker writable.
        # The outer launcher explicitly disables namespace creation by descendants.
        wrappers.append(["bwrap", "--unshare-user", "--disable-userns", "--assert-userns-disabled",
                         "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                         "--bind", str(work), str(work), "--"])
    diagnostics = []
    for wrapper in wrappers:
        simple = subprocess.run([*wrapper, "/usr/bin/true"], env=env, capture_output=True, text=True, timeout=30)
        if simple.returncode:
            diagnostics.append(simple.stderr.strip())
            continue
        control = subprocess.run([*wrapper, "/usr/bin/unshare", "--user", "--", "/usr/bin/true"],
                                 env=env, text=True, capture_output=True, timeout=30)
        if control.returncode and "Operation not permitted" in control.stderr:
            return [*wrapper, *command], env
        diagnostics.append(control.stderr.strip() or "Namespace probe succeeded")
    raise UnavailableFixture("Could not establish a restricted process with a working plain command: " + str(diagnostics))


def missing_file(error):
    status = "blocked" if support.missing_prerequisite(error) else "failed"
    return {"status": status, "reason": f"FileNotFoundError: {error}"}


def observe(operation, *args):
    try:
        return operation(*args)
    except UnavailableFixture as error:
        return {"status": "blocked", "reason": str(error)}
    except FileNotFoundError as error:
        return missing_file(error)
    except (AssertionError, OSError, RuntimeError, ValueError, KeyError, StopIteration,
            zipfile.BadZipFile, subprocess.SubprocessError) as error:
        return {"status": "failed", "reason": f"{type(error).__name__}: {error}"}


def paired(observation, control, label):
    if observation["status"] == "passed" and control["status"] != "passed":
        return {**observation, "status": "unverified", "requiredControl": label,
                "controlStatus": control["status"], "reason": "The matching positive control did not pass"}
    return observation


def optional_blocker(validation, case, observation):
    if case not in ("network", "missingReadonlyTarget"):
        return False
    return validation != "hosted-linux-integration" or observation.get("category") == "permission"


def expect_line(command, env, expected):
    if expected not in run(command, env).splitlines():
        raise AssertionError("Missing " + expected)
    return {"status": "passed"}


def policy_case(reference, command, env, arguments):
    sandbox, _, _, work, _ = arguments
    positive = run([*command, "policy", *arguments], env)
    denial = int(next(line.split()[-1] for line in positive.splitlines() if line.startswith("ALLOW_DENY_ALLOW ")))
    requests = {name: (work / (name + ".json")).read_text() for name in ("allow", "deny")}
    allowed, denied = (json.loads(requests[name]) for name in ("allow", "deny"))
    if denied["filesystem"].pop("deniedPaths") != [str(sandbox / "marker.txt")] or allowed != denied:
        raise AssertionError("The paired controls changed something other than the denied path")
    for name, code, payload in (("allow", 0, MARKER.encode()), ("deny", denial, b""), ("allow", 0, MARKER.encode())):
        actual = reference.run(requests[name])
        if (actual["status"], actual["exitCode"], actual["timedOut"], actual["stdoutBytes"],
                actual["stdoutSha256"]) != (0, code, False, len(payload), hashlib.sha256(payload).hexdigest()):
            raise AssertionError("Independent native control disagrees with the " + name + " case")
    return {"status": "passed", "allowDenyAllow": [0, denial, 0], "nativeControl": "matched"}


def descriptor_case(reference, command, env, arguments):
    sandbox, _, _, work, _ = arguments
    with (sandbox / "marker.txt").open("rb") as parent:
        descriptor = fcntl.fcntl(parent.fileno(), fcntl.F_DUPFD_CLOEXEC, 128)
        try:
            output = run([*command, "descriptor", *arguments, descriptor], env, pass_fds=(descriptor,))
            if "DESCRIPTOR_VERIFIED" not in output.splitlines():
                raise AssertionError("Missing descriptor inheritance results")
            request = (work / "descriptor.json").read_text()
            observations = {}
            for close_on_exec in (False, True):
                os.set_inheritable(descriptor, not close_on_exec)
                native = reference.run(request, retain=False)
                prefix = "CALLER_DESCRIPTOR " + str(close_on_exec).lower() + " "
                exit_code = int(next(line[len(prefix):] for line in output.splitlines() if line.startswith(prefix)))
                if (native["status"], native.get("timedOut"), native.get("exitCode"), native.get("stderrBytes")) != (0, False, exit_code, 0):
                    observation = {key: native.get(key) for key in ("status", "exitCode", "timedOut", "stderrBytes")}
                    raise AssertionError(f"Caller descriptor mismatch closeOnExec={close_on_exec} SDK exit={exit_code} "
                                         f"native={json.dumps(observation, sort_keys=True)}")
                observations["closeOnExec" if close_on_exec else "inheritable"] = "visible" if exit_code == 0 else "absent"
        finally:
            os.close(descriptor)
    return {"status": "passed", "callerDescriptor": observations}


def sentinel_case(command, env, arguments):
    sandbox, _, profile, work, _ = arguments
    expect_line([*command, "sentinel-control", *arguments], env, "ALLOWED_SENTINEL_VERIFIED")
    negative, controlled_env = unavailable_command(profile, command, env, work)
    refusal = run([*negative, "unavailable", *arguments], controlled_env)
    reason = next(line.split()[-1] for line in refusal.splitlines() if line.startswith("NATIVE_BACKEND_REFUSED "))
    if (sandbox / "touched-by-workload").exists():
        raise AssertionError("Missing backend ran the sentinel command")
    return {"status": "passed", "sameRequestMissingBackend": reason, "sentinelAbsent": True}


def backend_case(reference, command, mode, profile, work):
    work.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    work.mkdir(mode=0o700)
    with profile_fixture(profile) as (helper, mapped):
        sandbox = mapped if mapped else work / "sandbox"
        sandbox.mkdir(exist_ok=True)
        marker = sandbox / "marker.txt"
        marker.write_text(MARKER)
        marker.chmod(0o644)
        env = dict(support.environment(work, profile), MXC_SECURITY_PUBLIC_PARENT=MARKER.strip())
        arguments = [sandbox, helper, profile, work, mode]
        cases = {}
        cases["corpus"] = observe(expect_line, [*command, "prepare", *arguments], env, "CORPUS_PREPARED")
        cases["environment"] = observe(expect_line, [*command, "environment", *arguments], env, "ENVIRONMENT_VERIFIED")
        cases["descriptor"] = observe(descriptor_case, reference, command, env, arguments)
        cases["noFallback"] = observe(sentinel_case, command, env, arguments)
        controls = (
            ("filesystem", policy_case, (reference, command, env, arguments)),
            ("siblingVisibility", sibling_visibility, (reference, command, env, work, sandbox, run)),
            ("missingReadonlyTarget", missing_readonly_target, (reference, command, env, work, sandbox, profile, run)),
            ("unixEndpoint", unix_endpoint.verify, (reference, command, env, work, sandbox, run)),
            ("filesystemVolume", filesystem_volume.verify, (reference, command, env, work, sandbox, profile, run)),
            ("mountedVersions", mounted_publications.verify, (reference, command, env, work, sandbox, profile, run)),
            ("publishedFile", published_file.verify, (reference, command, env, work, sandbox, run)),
            ("readonlyPublication", published_file.read_only_boundary, (reference, command, env, work, sandbox, profile, run)),
            ("ordinaryWrites", filesystem_controls, (reference, command, env, work, sandbox, run)),
            ("network", network_controls, (reference, command, env, work, sandbox, profile, run)),
            ("ui", ui_controls, (reference, command, env, work, run)),
        )
        for name, operation, args in controls:
            cases[name] = (observe(operation, *args) if cases["corpus"]["status"] == "passed"
                           else {"status": "not_run", "reason": "Serialized SDK policy corpus unavailable"})
        for name, result in cases.items():
            print(profile, mode, name, json.dumps(result), flush=True)
        return {"status": "passed", "positiveBackendAcceptance": cases["filesystem"]["status"] == "passed", **cases}


def owned_suite(name, mode, profile=None):
    command = [sys.executable, ROOT / "tests/lifetime/run_suite.py", "--suite", name]
    if mode == "native-image":
        command.append("--native-image")
    if profile:
        command.extend(["--backend", profile])
    try:
        result = subprocess.run(list(map(str, command)), cwd=ROOT, timeout=2400,
                                text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    except subprocess.TimeoutExpired as error:
        return {"status": "failed", "suite": name, "mode": mode, "reason": str(error)}
    status = {0: "passed", 2: "blocked"}.get(result.returncode, "failed")
    report = {"status": status, "suite": name, "mode": mode, "exitCode": result.returncode}
    if result.returncode:
        report["reason"] = result.stdout.strip().splitlines()[-6:]
    print(name, mode, profile or "", json.dumps(report), flush=True)
    return report


def loader_controls(private, native_image, digest):
    command = [sys.executable, HERE / "loader_receipt.py", private / "loader-owned"]
    if native_image:
        command.append("--native-image")
    result = subprocess.run(command, cwd=ROOT, timeout=2700, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    reports = [json.loads(line) for line in result.stdout.splitlines() if line.startswith('{') and '"suite": "loader"' in line]
    if len(reports) != 1 or result.returncode not in (0, 2):
        raise RuntimeError(f"Loader control exited {result.returncode} without a complete result: {result.stdout[-2000:]}")
    report = reports[0]
    if (report["jarSha256"] != digest or not report["classpath"] or not report["jpms"] or not report["readonly"]
            or not report["interruptedExtraction"] or report["nativeImage"] != native_image
            or set(report["fixtureLabels"]) != set(LOADER_FIXTURES)):
        raise AssertionError("Loader receipt has different candidate bytes, modes, or fixture coverage")
    status = report["noexecFixture"]["status"]
    if status not in ("passed", "blocked", "deferred") or (result.returncode == 2) != (status == "blocked") or (status == "passed") != report["noexec"]:
        raise AssertionError("Loader exit differs from its reported noexec observation")
    if status == "deferred" and (os.environ.get("MXC_CI_VALIDATION_PROFILE") != "hosted-linux-integration"
                                or report["noexecFixture"].get("category") != "permission"):
        raise AssertionError("Noexec deferral requires a measured hosted permission blocker")
    inputs = sorted((ROOT / "tests/loader").glob("*.py")) + sorted((ROOT / "tests/loader").glob("*.java"))
    inputs.append(ROOT / "tests/api/support.py")
    report["sourceSha256"] = hashlib.sha256(b"".join(path.name.encode() + b"\0" + path.read_bytes() for path in inputs)).hexdigest()
    report["jvmEvidence"] = "Packaged resource, directory, cache and shutdown checks; ABI/ELF negatives use controlled fixtures."
    report["aotEvidence"] = "Real packaged loader open in the compiled image" if native_image else "not_run"
    print("Owned loader results", json.dumps(report), flush=True)
    return report


def loader_fixture_image(case, tools, private, dependencies, output, runtime):
    owner = private / "loader-owned"
    directory = owner / "workspace" / case
    fixture = directory / "fixture-only.jar"
    member = "META-INF/korda-mxc/" + runtime + "/native/libmxc_ffi.so"
    with zipfile.ZipFile(fixture) as archive:
        library = archive.read(member)
    if case in ("elf-class", "elf-machine"):
        # The public diagnostic groups both ELF header fields. Establish which
        # field changed, using the matching inert positive fixture as control.
        with zipfile.ZipFile(owner / "workspace/control/fixture-only.jar") as archive:
            expected = bytearray(archive.read(member))
        native_machine = 62 if runtime == "linux-x86_64" else 183
        if (len(expected) < 64 or expected[:6] != b"\x7fELF\x02\x01"
                or int.from_bytes(expected[18:20], "little") != native_machine):
            raise AssertionError("The ELF control is not a matching 64-bit native library")
        if case == "elf-class":
            expected[4] = 1
        else:
            expected[18:20] = (183 if runtime == "linux-x86_64" else 62).to_bytes(2, "little")
        if library != expected:
            raise AssertionError("Unexpected native bytes for controlled " + case)
    compiled = os.pathsep.join(map(str, [owner / "classes", fixture, *dependencies]))
    image = linux.native_image(tools.java_tool("native-image"), [ROOT / "tests/loader/LoaderProbe.java"],
                               fixture, compiled, output, main_class="acceptance.loader.LoaderProbe", name="loader-fixture")
    cache = directory / "aot-cache"
    cache.mkdir(mode=0o700)
    mode, detail = LOADER_FIXTURES[case]
    arguments = [mode] if case == "control" else [mode, "RUNTIME_MISMATCH", detail]
    lines = run([image, *arguments], dict(os.environ, XDG_CACHE_HOME=str(cache))).splitlines()
    if case == "control":
        loaded = list(cache.rglob("libmxc_ffi.so"))
        if (len(loaded) != 1 or lines != [f"LOADED {runtime} 1.1.0 {loaded[0]}"]
                or support.digest(loaded[0]) != hashlib.sha256(library).hexdigest()):
            raise AssertionError("AOT positive control did not load its own newly extracted native fixture")
    elif lines != ["EXPECTED RUNTIME_MISMATCH"]:
        raise AssertionError(f"AOT {case} failed to confirm the expected loader refusal: {lines}")
    return {"status": "passed", "fixtureOnly": True, "fixtureJarSha256": support.digest(fixture),
            "nativeSha256": hashlib.sha256(library).hexdigest(), "imageSha256": support.digest(image),
            "observation": lines[0] if case != "control" else "LOADED " + runtime + " 1.1.0",
            "mode": mode, "diagnostic": detail}


def loader_fixture_results(tools, private, dependencies, output, runtime):
    control = observe(loader_fixture_image, "control", tools, private, dependencies, output, runtime)
    yield "control", control
    for case in LOADER_FIXTURES:
        if case != "control":
            observation = observe(loader_fixture_image, case, tools, private, dependencies, output, runtime)
            yield case, paired(observation, control, "loader-fixture/native-image/control")


def parse_control(reference):
    value = reference.run("{")
    if value["status"] != 1 or not value["nativeDetail"]["message"]:
        raise AssertionError("Genuine unrelated native parse-error control did not fail as expected")
    return {"status": "passed", "nativeStatus": value["status"], "message": value["nativeDetail"]["message"]}


def probe_case(command, arguments, work, profile, expected):
    return expect_line([*command, *arguments], support.environment(work, profile), expected)


def external_case(command, case, directory, runtime, pristine_work, profile):
    env = support.environment(pristine_work, profile)
    libs = list(Path(env["XDG_CACHE_HOME"]).glob("izuloom/korda-mxc/v1/*/" + runtime + "/*/native/libmxc_ffi.so"))
    if len(libs) != 1:
        raise AssertionError("Expected exactly one verified native library in the private pristine cache")
    shutil.copytree(libs[0].parent.parent, directory)
    if case == "external-writable":
        directory.chmod(0o722)
    return expect_line([*command, case, directory], env, "EXTERNAL_VERIFIED " + case)


def tamper_case(mode, tools, jar, dependencies, classes, output, sources, damaged, cache, profile, entry):
    env = support.environment(cache, profile)
    damaged_jar(jar, damaged, entry)
    probe = launcher(mode, tools, damaged, dependencies, classes, output, sources)
    expect_line([*probe, "damaged"], env, "DAMAGED_RUNTIME_REJECTED")
    return {"status": "passed", "code": "RUNTIME_MISMATCH"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("jvm", "native-image"))
    parser.add_argument("--backend", choices=linux.PROFILES)
    parser.add_argument("--validation-profile", choices=("full", "local-linux-integration"))
    args = parser.parse_args()
    return run_check(args, ROOT / "target/security", verify_driver=True)


def run_check(args, output, *, verify_driver=False):
    validation = args.validation_profile or os.environ.get("MXC_CI_VALIDATION_PROFILE") or (
        "local-linux-integration" if args.mode or args.backend else "full")
    valid = validation in ("full", "local-linux-integration", "hosted-linux-integration")
    scope = validation if valid else "invalid"
    name = f"evidence-{scope}-{args.mode or 'all'}-{args.backend or 'all'}.json"
    output.mkdir(parents=True, exist_ok=True)
    with (output / "security.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        receipt = output / name
        receipt.unlink(missing_ok=True)
        with tempfile.TemporaryDirectory(dir=output) as staging:
            pending = Path(staging) / name
            try:
                if not valid:
                    raise ValueError("Unknown validation profile: " + validation)
                if verify_driver:
                    subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", str(HERE),
                                    "-p", "test_*.py"], cwd=ROOT, check=True)
                with tempfile.TemporaryDirectory(prefix=".mxc-security-", dir=Path.home()) as private:
                    status = check(args, Path(private), output, Path(staging), validation)
                if not pending.is_file():
                    raise RuntimeError("Security driver did not produce its scoped acceptance receipt")
            except (AssertionError, OSError, RuntimeError, ValueError, KeyError, zipfile.BadZipFile,
                    subprocess.SubprocessError) as error:
                disposition = missing_file(error) if isinstance(error, FileNotFoundError) else {
                    "status": "failed", "reason": f"{type(error).__name__}: {error}"}
                status = 2 if disposition["status"] == "blocked" else 1
                pending.write_text(json.dumps({**disposition, "validationProfile": validation,
                                               "completeNode": False, "lanes": {}}, indent=2) + "\n")
                print(disposition["status"].upper(), disposition["reason"], file=sys.stderr)
            pending.replace(receipt)
            return status


def backend_scope(validation, backend):
    registered = CHECKS["mxc-security-tests"]["backends"]
    if backend is not None:
        if backend not in registered:
            raise ValueError("Unregistered security backend: " + backend)
        return [backend], {}
    selected = os.environ.get("MXC_CI_BACKEND_PROFILES")
    reasons = os.environ.get("MXC_CI_DEFERRED_PROFILES")
    if selected is None and reasons is None and validation != "hosted-linux-integration":
        return list(registered), {}
    if selected is None or (validation != "full" and reasons is None):
        raise ValueError("A scoped security check needs explicit selected and deferred profiles")
    profiles = json.loads(selected)
    deferred = json.loads(reasons, object_pairs_hook=unique_keys) if reasons is not None else {}
    if (not isinstance(profiles, list) or any(name not in registered for name in profiles)
            or len(profiles) != len(set(profiles)) or not isinstance(deferred, dict)
            or any(name not in registered or not isinstance(reason, str) or not reason.strip()
                   for name, reason in deferred.items()) or deferred.keys() & set(profiles)):
        raise ValueError("Unknown, duplicate or conflicting security backend observations")
    for name in registered:
        if name in profiles or name in deferred:
            continue
        # The strict dispatcher prunes profiles with missing tools before
        # invoking the driver. Retain the actual prerequisite reason.
        missing = [tool for tool in BACKENDS[name]["commands"] if not shutil.which(tool)]
        if validation != "full" or not missing:
            raise ValueError("No security selection or prerequisite observation for " + name)
        deferred[name] = "Missing executables: " + ", ".join(missing)
    return profiles, deferred


def verify_candidate(jar, expected):
    actual = support.digest(jar)
    if actual != expected:
        raise AssertionError(f"Candidate main-JAR changed during the security checks: expected {expected}, observed {actual}")
    return {"status": "passed", "sha256": actual}


def check(args, private, output, receipt_directory, validation):
    # The native supervisor locates ordinary iptables tools through PATH.
    # Debian installs these executables outside an unprivileged login's default.
    paths = os.environ.get("PATH", os.defpath).split(os.pathsep)
    paths.extend(path for path in ("/usr/sbin", "/sbin") if Path(path).is_dir())
    os.environ["PATH"] = os.pathsep.join(dict.fromkeys(paths))
    tools, jar, classpath, reference_lib, evidence = support.candidate(private / "cohort")
    reference = linux.Reference(reference_lib)
    profiles, deferred = backend_scope(validation, args.backend)
    evidence["selectedBackends"] = profiles
    evidence["deferredBackends"] = deferred
    cache_profile = profiles[0] if profiles else "host-independent"
    modes = [args.mode] if args.mode else ["jvm", "native-image"]
    sources = [ROOT / "tests" / path for path in ("integration/parity/PolicyCorpus.java", "policy/PolicySuite.java",
               "process/BackendSupport.java", "lifetime/TestSupport.java", "dev/DevMechanisms.java")]
    sources.extend([HERE / "SecurityProbe.java", HERE / "DescriptorControl.java"])
    classes = private / "classes"
    compilation = observe(tools.compile_tests, sources, classpath, classes)
    compiled = not isinstance(compilation, dict)
    dependencies = [path for path in classpath.split(os.pathsep) if Path(path).resolve() != jar]
    results = {}
    failures, blocked, required_blocked = [], [], []

    def record(key, report, *, optional=False):
        results[key] = report
        if report["status"] == "failed":
            failures.append(key)
        elif report["status"] in ("blocked", "unverified"):
            (blocked if optional else required_blocked).append(key)
        return report

    if not compiled:
        record("compile-probe", compilation)
    loader = observe(loader_controls, private, "native-image" in modes, evidence["jarSha256"])
    results["loader"] = loader
    if loader.get("status") == "failed":
        failures.append("loader")
    elif loader["noexecFixture"]["status"] == "blocked":
        required_blocked.append("loader/noexec")
    elif loader["noexecFixture"]["status"] == "deferred":
        blocked.append("loader/noexec")
    if "native-image" in modes:
        for case, result in loader_fixture_results(tools, private, dependencies, output, evidence["host"]["runtimeId"]):
            record("loader-fixture/native-image/" + case, result)
    malformed = record("unrelated-native-error", observe(parse_control, reference))
    for mode in modes:
        for profile, reason in deferred.items():
            key = f"{profile}/{mode}"
            results[key] = {"status": "deferred", "reason": reason}
            blocked.append(key)
        for suite in ("ownership", "errors", "callback-mechanisms", "io-mechanisms"):
            record(suite + "/" + mode, observe(owned_suite, suite, mode))
        normal = observe(launcher, mode, tools, jar, dependencies, classes, output, sources) if compiled else None
        if isinstance(normal, dict):
            record("launcher/" + mode, normal)
            normal = None
        unavailable = {"status": "not_run", "reason": "No working security probe launcher for " + mode}
        pristine_work = private / (mode + "-pristine-cache")
        pristine = (observe(probe_case, normal, ["pristine", mode], pristine_work, cache_profile, "PRISTINE_RUNTIME_VERIFIED")
                    if normal else unavailable)
        if pristine["status"] == "passed":
            pristine["nativeVersion"] = "1.1.0"
        record("pristine/" + mode, pristine)
        for case, expected in (("policy-mechanisms", "POLICY_MECHANISMS_VERIFIED"), ("dev-mechanisms", "DEV_MECHANISMS_VERIFIED")):
            record(case + "/" + mode, observe(probe_case, normal, [case], pristine_work, cache_profile, expected) if normal else unavailable)
        if malformed["status"] == "passed" and normal:
            classifier = observe(probe_case, normal, ["classifier", str(malformed["nativeStatus"]), malformed["message"]],
                                 pristine_work, cache_profile, "REFUSAL_CLASSIFIER_VERIFIED")
        else:
            classifier = unavailable if not normal else {"status": "not_run", "reason": "Unrelated native-error control failed"}
        record("refusal-classifier/" + mode, classifier)
        if not profiles:
            key = "ui-preflight/" + mode
            record(key, observe(lambda: hosted_ui_preflight(normal, support.environment(pristine_work, cache_profile), pristine_work, run))
                   if normal else unavailable)
        runtime = evidence["host"]["runtimeId"]
        for case in ("external", "external-writable"):
            result = (observe(external_case, normal, case, private / (mode + "-" + case), runtime, pristine_work, cache_profile)
                      if pristine["status"] == "passed" else {"status": "not_run", "reason": "Pristine extraction unavailable"})
            if case == "external-writable":
                result = paired(result, results["external/" + mode], "external/" + mode)
            record(case + "/" + mode, result)

        for profile in profiles:
            key = f"{profile}/{mode}"
            missing = support.backend_missing(profile, evidence["host"])
            if missing:
                record(key, {"status": "blocked", "reason": missing}, optional=True)
                continue
            work = private / profile / mode
            lane = observe(backend_case, reference, normal, mode, profile, work) if normal else dict(unavailable)
            # PTY owns a separate launcher and private fixture.
            lane["pty"] = observe(owned_suite, "pty", mode, profile)
            status = lane["status"]
            if status == "failed":
                failures.append(key)
            elif status == "blocked":
                required_blocked.append(key)
            for name, case in lane.items():
                if not isinstance(case, dict):
                    continue
                label = key + "/" + name
                if case["status"] == "failed":
                    failures.append(label)
                    status = "failed"
                elif case["status"] == "blocked":
                    if optional_blocker(validation, name, case):
                        blocked.append(label)
                    else:
                        required_blocked.append(label)
                        if status == "passed":
                            status = "blocked"
                if name == "network" and case.get("dns", {}).get("standardPortPending"):
                    blocked.append(label + "/dns/udp53")
            lane["status"] = status
            results[key] = lane
            print(key, json.dumps(lane), flush=True)
        prefix = "META-INF/korda-mxc/" + runtime + "/"
        entries = ["native/libmxc_ffi.so", "runtime.json"] if mode == "jvm" else ["native/libmxc_ffi.so"]
        for index, entry in enumerate(entries):
            result = (observe(tamper_case, mode, tools, jar, dependencies, classes, output, sources,
                              private / f"{mode}-damaged-{index}.jar",
                              private / f"{mode}-cache-{index}", cache_profile, prefix + entry)
                      if compiled else {"status": "not_run", "reason": "Security probe compilation failed"})
            record(f"damaged/{mode}/{entry}", paired(result, pristine, "pristine/" + mode))
    record("candidate-identity", observe(verify_candidate, jar, evidence["jarSha256"]))
    return write_report(receipt_directory, args, validation, modes, profiles, evidence, results, failures, blocked, required_blocked)


def write_report(output, args, validation, modes, profiles, evidence, results, failures, blocked, required_blocked):
    evidence["lanes"] = results
    coverage = json.loads((HERE / "coverage.json").read_text())
    ui_results = {key: value for key, value in results.items() if value.get("ui")}
    passed = [key for key, value in ui_results.items()
              if value["status"] == "passed" and value.get("positiveBackendAcceptance") is True]
    for row in coverage["sourceRows"]:
        row["verifiedLanes"] = [key for key, value in ui_results.items() if set(row["cases"]).issubset(value["ui"].get("verified", []))]
        row["evidence"] = "integration_verified" if row["verifiedLanes"] else "not_run"
    evidence["sourceCoverage"] = coverage
    evidence["validationProfile"] = validation
    required = {f"{profile}/{mode}" for profile in linux.PROFILES for mode in ("jvm", "native-image")}
    pending = [*blocked, *required_blocked, *coverage["releasePending"]]
    evidence["pairedControls"] = {}
    for case, keys in coverage["laneControls"].items():
        observed = {}
        for lane in sorted(required):
            backends = coverage.get("laneControlBackends", {}).get(case, linux.PROFILES)
            if lane.split("/", 1)[0] not in backends:
                observed[lane] = {"status": "not_applicable", "reason": "The pinned provider monitor belongs to Bubblewrap"}
                continue
            value = results.get(lane, {})
            for key in keys:
                if key not in value:
                    inherited = value.get("status")
                    status = inherited if inherited in ("failed", "blocked", "deferred") else "not_run"
                    reason = value.get("reason", "This invocation has no terminal observation for this case")
                    if status == "not_run" and (inherited == "passed" or results.get(lane, {}).get("status") == "passed"):
                        status = "failed"
                        reason = "A completed backend lane omitted its required paired control"
                        failures.append(f"{case}/{lane}")
                        if lane in passed:
                            passed.remove(lane)
                    value = {"status": status, "reason": reason}
                    break
                value = value[key]
            observed[lane] = {"status": value["status"]}
            if value["status"] != "passed":
                reason = value.get("reason", value["status"])
                observed[lane]["reason"] = reason
                pending.append(f"{case}/{lane}: {reason}")
        evidence["pairedControls"][case] = observed
    evidence["pending"] = pending
    evidence["failures"] = failures
    ui_complete = all(required.issubset(row["verifiedLanes"]) for row in coverage["sourceRows"])
    evidence["completeNode"] = required.issubset(passed) and ui_complete and not (evidence["pending"] or failures)
    path = output / (f"evidence-{validation}-{args.mode or 'all'}-{args.backend or 'all'}.json")
    with tempfile.NamedTemporaryFile(mode="w", dir=output, delete=False) as receipt:
        json.dump(evidence, receipt, indent=2, sort_keys=True)
        receipt.write("\n")
    os.replace(receipt.name, path)
    print(json.dumps({"jarSha256": evidence["jarSha256"], "profile": validation,
                      "verifiedLanes": passed, "failures": failures, "pending": evidence["pending"]}), flush=True)
    if failures:
        return 1
    if required_blocked:
        return 2
    if validation == "full" and not evidence["completeNode"]:
        return 2
    if validation == "hosted-linux-integration" and not profiles:
        # Both packaged integrity controls and each independent owned suite completed.
        # Every omitted real profile has a separate prerequisite receipt above.
        return 0
    if args.backend or "MXC_CI_BACKEND_PROFILES" in os.environ or validation == "hosted-linux-integration":
        requested = {f"{profile}/{mode}" for profile in profiles for mode in modes}
        return 0 if requested and requested.issubset(passed) else 2
    return 0 if all(any(key.endswith("/" + mode) for key in passed) for mode in modes) else 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except FileNotFoundError as missing:
        report = missing_file(missing)
        print(report["status"].upper(), report["reason"], file=sys.stderr)
        raise SystemExit(2 if report["status"] == "blocked" else 1)
