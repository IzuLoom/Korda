#!/usr/bin/env python3
"""Compare the real candidate SDK and pinned native engine on explicit Linux profiles."""
from __future__ import annotations

import argparse
import contextlib
import base64
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import time
import tempfile
import re

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/integration/parity"))
import support
from upstream import Reference

sys.path.insert(0, str(ROOT))
from eng.build.check_task import BACKENDS
from eng.release.products import unique_keys

PROFILES = ("bubblewrap", "lxc-unprivileged", "lxc-privileged")
MAIN = "acceptance.parity.ParityMain"


def execute(command, *, environment=None, timeout=900):
    print("+ " + shlex.join(map(str, command)), flush=True)
    return subprocess.run(list(map(str, command)), cwd=ROOT, env=environment, timeout=timeout)


IMAGE_FLAGS = ("-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g", "--enable-native-access=ALL-UNNAMED")


def classpath_entry(path):
    if path.is_file():
        return {"file": path.name, "sha256": support.digest(path)}
    if not path.is_dir():
        raise FileNotFoundError(f"Native Image classpath input is unavailable: {path}")
    return {"directory": [[entry.relative_to(path).as_posix(), support.digest(entry)]
                          for entry in sorted(path.rglob("*")) if entry.is_file()]}


def native_image(compiler, sources, jar, compiled, output, *, main_class, name, flags=IMAGE_FLAGS):
    compiler = Path(compiler)
    identity = {
        "jarSha256": support.digest(jar),
        "sources": [[source.name, support.digest(source)] for source in sources],
        "classpath": [classpath_entry(Path(entry)) for entry in compiled.split(os.pathsep)],
        "compiler": {"executable": str(compiler.resolve(strict=True)), "programSha256": support.digest(compiler),
                     "version": subprocess.check_output([compiler, "--version"], text=True)},
        "flags": list(flags), "mainClass": main_class,
    }
    key = hashlib.sha256(json.dumps(identity, sort_keys=True).encode()).hexdigest()
    directory = output / "images" / key
    directory.mkdir(parents=True, exist_ok=True)
    binary = directory / name
    marker = directory / "image-inputs.json"
    with (directory / "build.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            receipt = json.loads(marker.read_text())
        except (FileNotFoundError, json.JSONDecodeError, UnicodeDecodeError):
            receipt = None
        if (isinstance(receipt, dict) and receipt.get("inputs") == identity and binary.is_file()
                and os.access(binary, os.X_OK) and receipt.get("imageSha256") == support.digest(binary)):
            return binary
        with tempfile.TemporaryDirectory(dir=directory) as temporary:
            image = Path(temporary) / binary.name
            result = execute([compiler, *flags, "-cp", compiled, main_class, image], timeout=1800)
            if result.returncode or not image.is_file() or not os.access(image, os.X_OK):
                raise RuntimeError(f"{name} Native Image build did not produce an executable (exit {result.returncode})")
            verified = Path(temporary) / marker.name
            verified.write_text(json.dumps({"inputs": identity, "imageSha256": support.digest(image)}, indent=2) + "\n")
            image.replace(binary)
            verified.replace(marker)
    return binary


def build(tools, jar, classpath, output, *, workspace, image=False):
    sources = sorted((ROOT / "tests/integration/parity").glob("*.java"))
    compiled = tools.compile_tests(sources, classpath, workspace / "classes")
    dependencies = workspace / "test-dependencies.txt"
    tools.maven("-f", "modules/mxc/pom.xml", "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
                "-DincludeScope=test", "-Dmdep.outputFile=" + str(dependencies))
    testpath = os.pathsep.join([compiled, dependencies.read_text().strip()])
    junit = tools.compile_tests(sorted((ROOT / "tests/integration/linux").glob("*.java")), testpath, workspace / "junit-classes")
    binary = native_image(tools.java_tool("native-image"), sources, jar, compiled, output,
                          main_class=MAIN, name="linux-parity") if image else None
    return compiled, junit, binary


def comparable(result):
    return {key: value for key, value in result.items() if key not in ("stdout", "stderr")}


def replay(reference, directory, report, *, lifecycle_only=False):
    controls = []
    refusals = report.get("lifecycleRefusals", [])
    if len(refusals) != 18:
        raise AssertionError("Missing exact native local-lifecycle refusal cases")
    for row in refusals:
        if reference.lifecycle(row["request"], row["dryRun"]) != row["status"]:
            raise AssertionError("Java/native local lifecycle refusal differs")
    if lifecycle_only:
        if report.get("cases") or report.get("status") != "lifecycle-only":
            raise AssertionError("Expected only the backend-independent lifecycle controls")
        return controls
    rows = report.get("cases", [])
    if not rows and (directory / "requests/baseline.json").is_file():
        # A native error may be raised before the Java capture result exists.
        rows = [{"id": "baseline", "transport": "pipes", "inputBytes": 0}]
    for row in rows:
        request = (directory / "requests" / (row["id"] + ".json")).read_text()
        markers = None
        if row["id"] in ("forced-termination", "container-stop"):
            expected = {name: f"termination {name} ready\n" for name in ("stdout", "stderr")}
            if row.get("killAfterOutput") != expected:
                raise AssertionError("Missing termination readiness assertions: " + row["id"])
            reason = "TERMINATED" if row["id"] == "forced-termination" else "CLIENT_CLOSED"
            if row.get("reason") != reason or row.get("timedOut") is not False or row["exitCode"] == 0:
                raise AssertionError("Termination must interrupt the live child: " + row["id"])
            markers = {name: marker.encode("ascii") for name, marker in expected.items()}
        start = time.monotonic_ns()
        observation = reference.run(request, input_length=row["inputBytes"],
                input_bytes=base64.b64decode(row["inputBase64"], validate=True) if "inputBase64" in row else None,
                pty=row["transport"] == "pty", inherited=row["transport"] == "inherited",
                read_delay_ms=row.get("readDelayMillis", 0), kill_after_output=markers,
                resize=row.get("resize"), wait_prefix=row.get("waitPrefix", "").encode() or None)
        observation["completeCallNanos"] = time.monotonic_ns() - start
        observation["id"] = row["id"]
        observation["requestSha256"] = hashlib.sha256(request.encode()).hexdigest()
        if "exitCode" in row:
            if observation["status"] != 0:
                raise AssertionError("SDK success-shaped result differs from native spawn error: " + row["id"])
            for key in ("exitCode", "timedOut", "inputBytes", "stdoutBytes", "stdoutSha256", "stderrBytes", "stderrSha256"):
                if row[key] != observation[key]:
                    detail = (f"; SDK stderr={row['stderrSample']!r}, native stderr={observation['stderr'][:256]!r}"
                              if markers else "")
                    raise AssertionError(f"Same-policy parity mismatch in {row['id']}/{key}: "
                                         f"Java={row[key]!r}, native={observation[key]!r}{detail}")
        elif observation["status"] != report.get("nativeStatus"):
            raise AssertionError("SDK and native baseline status disagree")
        controls.append(comparable(observation))
    if not controls:
        raise AssertionError("No real native control was executed")
    return controls


def confirmed_block(report, controls, host):
    # A failed sandbox is not automatically an environmental skip. This narrowly
    # recognizes the independently probed host restriction seen on this service.
    marker = "NETLINK_ROUTE socket: Operation not permitted"
    if report.get("status") == "baseline-unavailable" and marker in report.get("baselineStderr", ""):
        control = controls[0]
        if (not host["netlinkRoute"]["available"] and host["netlinkRoute"].get("errno") == 1
                and control.get("status") == 0 and control.get("exitCode") != 0):
            return "Host denies NETLINK_ROUTE needed by the requested private network namespace; independent native and SDK paths agree"
    return None


def run_lane(tools, junit, binary, reference, workload, output, host, profile, mode, scratch=None, *, lifecycle_only=False):
    directory = output / profile / mode
    directory.mkdir(parents=True, exist_ok=True)
    before_fds = len(list(Path("/proc/self/fd").iterdir()))
    if mode == "jvm":
        command = [tools.java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-ea",
                   "-Dmxc.parity.output=" + str(directory), "-Dmxc.parity.workload=" + str(workload),
                   "-Dmxc.parity.backend=" + profile, "-Dmxc.parity.runtime=" + host["runtimeId"],
                   "-cp", junit, "acceptance.linux.ParityLauncher"]
    else:
        command = [binary, directory, workload, profile, host["runtimeId"]]
    evidence_path = directory / "java-observations.json"
    with tempfile.TemporaryDirectory(prefix=".korda-parity-", dir=Path.home()) as private:
        environment = support.environment(Path(private), profile)
        environment["MXC_PARITY_LIFECYCLE_ONLY"] = "1" if lifecycle_only else "0"
        if scratch is not None:
            environment["MXC_PARITY_SANDBOX"] = str(scratch)
        result = execute(command, environment=environment)
        if result.returncode in (0, 2):
            support.selected_cache(Path(environment["XDG_CACHE_HOME"]), host["runtimeId"])
    if not evidence_path.is_file():
        raise AssertionError("SDK corpus did not emit its terminal observation; exit=" + str(result.returncode))
    observed = json.loads(evidence_path.read_text())
    controls = replay(reference, directory, observed, lifecycle_only=lifecycle_only)
    if len(list(Path("/proc/self/fd").iterdir())) != before_fds:
        raise AssertionError("Independent native control retained an owned descriptor")
    expected_image = mode == "native-image"
    if observed.get("nativeImage") != expected_image:
        raise AssertionError("RuntimeInfo.nativeImage disagrees with the actual consumer mode")
    (directory / "native-observations.json").write_text(json.dumps(controls, sort_keys=True, indent=2) + "\n")
    if lifecycle_only:
        if result.returncode:
            raise AssertionError("Backend-independent SDK lifecycle controls failed")
        return {"status": "passed", "classification": "integration_verified", "lifecycleRefusalPairs": 18,
                "positiveBackendAcceptance": False}
    reason = confirmed_block(observed, controls, host)
    if reason:
        return {"status": "blocked", "classification": "integration_verified", "reason": reason,
                "positiveBackendAcceptance": False, "samePolicyFailureParity": True,
                "javaExit": result.returncode, "nativeCases": len(controls), "lifecycleRefusalPairs": 18}
    if result.returncode != 0 or observed.get("status") != "passed":
        raise AssertionError("Real backend failed without an independently confirmed platform limitation")
    if len(controls) != (20 if profile == "bubblewrap" else 19):
        raise AssertionError("The required same-policy corpus was not completely executed")
    return {"status": "passed", "classification": "integration_verified", "nativeCases": len(controls), "lifecycleRefusalPairs": 18,
            "positiveBackendAcceptance": True, "selectedRuntime": host["runtimeId"]}


class BackendFixtureUnavailable(FileNotFoundError):
    """A required, independently checked host fixture cannot be provisioned."""


@contextlib.contextmanager
def profile_fixture(profile, built_workload, *, directory=None):
    """Grant a mapped LXC uid access only to the disposable workload and sandbox."""
    if profile != "lxc-unprivileged" and directory is None:
        yield built_workload, None
        return
    uid = None
    if profile == "lxc-unprivileged":
        config = Path.home() / ".config/lxc/default.conf"
        mapping = re.search(r"(?m)^\s*lxc\.idmap\s*=\s*u\s+0\s+(\d+)\s+\d+\s*$",
                            config.read_text() if config.is_file() else "")
        uid = os.environ.get("MXC_TEST_LXC_ROOT_UID") or (mapping.group(1) if mapping else None)
        if uid is None or not uid.isdecimal() or not shutil.which("setfacl"):
            raise BackendFixtureUnavailable("LXC tests need the configured subordinate root UID and setfacl for their private fixtures")
    workspace = (tempfile.TemporaryDirectory(prefix="mxc-parity-", dir="/var/tmp") if directory is None
                 else contextlib.nullcontext(directory))
    with workspace as temporary:
        root = Path(temporary)
        tools_dir = root / "tools"
        sandbox = root / "sandbox"
        tools_dir.mkdir()
        sandbox.mkdir()
        child = tools_dir / "workload"
        shutil.copyfile(built_workload, child)
        child.chmod(0o700)
        if uid is not None:
            subprocess.run(["setfacl", "-m", f"u:{uid}:--x", root], check=True)
            subprocess.run(["setfacl", "-m", f"u:{uid}:r-x", tools_dir, child], check=True)
            subprocess.run(["setfacl", "-m", f"u:{uid}:rwx,d:u:{uid}:rwx", sandbox], check=True)
        yield child, sandbox


def complete_host_lane(lanes):
    required = {profile + "/" + mode for profile in PROFILES for mode in ("jvm", "native-image")}
    return (set(lanes) == required and all(lane.get("status") == "passed" and
            lane.get("positiveBackendAcceptance") is True for lane in lanes.values()))


def selected_names(names, allowed, label):
    if (not isinstance(names, (list, tuple)) or any(name not in allowed for name in names)
            or len(names) != len(set(names))):
        raise ValueError("Invalid or duplicate Linux parity " + label)
    return list(names)


def backend_scope(explicit):
    if explicit is not None:
        selected = selected_names(explicit, PROFILES, "explicit backend selection")
        if not selected:
            raise ValueError("An explicit parity backend selection cannot be empty")
        return "explicit", selected, {}

    scope = os.environ.get("MXC_CI_VALIDATION_PROFILE", "full")
    if scope not in ("full", "local-linux-integration", "hosted-linux-integration"):
        raise ValueError("Unknown Linux parity validation profile: " + scope)
    selection = os.environ.get("MXC_CI_BACKEND_PROFILES")
    reasons = os.environ.get("MXC_CI_DEFERRED_PROFILES")
    if scope != "full" and (selection is None or reasons is None):
        raise ValueError("Scoped Linux parity requires both selected and deferred backend observations")
    selected = selected_names(json.loads(selection) if selection is not None else PROFILES, PROFILES, "backend selection")
    deferred = json.loads(reasons, object_pairs_hook=unique_keys) if reasons is not None else {}
    if (not isinstance(deferred, dict) or any(name not in PROFILES or not isinstance(reason, str)
            or not reason.strip() for name, reason in deferred.items()) or set(selected) & deferred.keys()):
        raise ValueError("Invalid or overlapping Linux parity deferrals")
    if scope == "full":
        if deferred:
            raise ValueError("Full Linux parity cannot use host-integration deferrals")
        for profile in PROFILES:
            if profile in selected:
                continue
            # The strict dispatcher removes profiles missing registered commands.
            missing = [name for name in BACKENDS[profile]["commands"] if not shutil.which(name)]
            if not missing:
                raise ValueError("Full Linux parity cannot omit available backend " + profile)
            deferred[profile] = "Missing executables: " + ", ".join(missing)
    if set(selected) | deferred.keys() != set(PROFILES):
        raise ValueError("Every Linux parity backend needs an execution or a concrete deferral")
    return scope, selected, deferred


def run(*, profiles=None, modes=None, output=None, verify_driver=False):
    output = Path(output or ROOT / "target/linux-parity").resolve()
    output.mkdir(parents=True, exist_ok=True)
    receipt = output / "evidence.json"
    with (output / "parity.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        receipt.unlink(missing_ok=True)
        # A later partial run or failed preflight must not inherit another run's observations.
        for profile in (*PROFILES, "lifecycle"):
            for mode in ("jvm", "native-image"):
                lane = output / profile / mode
                for name in ("java-observations.json", "native-observations.json"):
                    (lane / name).unlink(missing_ok=True)
                for request in (lane / "requests").glob("*.json"):
                    request.unlink()

        with tempfile.TemporaryDirectory(dir=output) as staging:
            pending = Path(staging) / receipt.name
            evidence = None
            try:
                if verify_driver:
                    subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "tests/integration/linux",
                                    "-p", "test_*.py"], cwd=ROOT, check=True)
                status, evidence = measure(profiles, modes, output)
                return status, evidence
            except (AssertionError, OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError) as failure:
                blocked = isinstance(failure, FileNotFoundError) and support.missing_prerequisite(failure)
                evidence = {"status": "blocked" if blocked else "failed", "reason": str(failure),
                            "completeHostLane": False, "lanes": {}}
                raise
            finally:
                if evidence is not None:
                    pending.write_text(json.dumps(evidence, sort_keys=True, indent=2) + "\n")
                    pending.replace(receipt)


def measure(profiles, modes, output):
    scope, profiles, deferred = backend_scope(profiles)
    modes = selected_names(modes if modes is not None else ["jvm", "native-image"], ("jvm", "native-image"), "modes")
    if not modes:
        raise ValueError("Linux parity requires at least one runtime mode")
    tools, jar, classpath, library, evidence = support.candidate(output)
    evidence.update(modes=modes, profiles=profiles, lanes={}, validationProfile=scope, deferredBackends=deferred)
    evidence["platformScope"] = "Linux x86_64 resource executed; every bundled runtime inventory verified"
    evidence["limits"] = ["Observed child outcomes are compared; the native PTY bridge does not report its own reader error",
                          "Raw terminal input close is not treated as a terminal half-close or application acknowledgement"]
    with tempfile.TemporaryDirectory(prefix="java-", dir=output) as workspace:
        _, junit, binary = build(tools, jar, classpath, output, workspace=Path(workspace), image="native-image" in modes)
        if "native-image" in modes:
            evidence["nativeImage"] = {"sha256": support.digest(binary), "bytes": binary.stat().st_size,
                                       "inputsSha256": binary.parent.name,
                                       "resources": "All bundled runtime families retained by SDK metadata"}
        child = support.workload(output / "fixtures")
        reference = Reference(library)
        for profile, reason in deferred.items():
            for mode in modes:
                evidence["lanes"][profile + "/" + mode] = {
                    "status": "blocked" if scope == "full" else "deferred", "classification": "not_run",
                    "reason": reason, "positiveBackendAcceptance": False}
        for profile in profiles or ["lifecycle"]:
            missing = support.backend_missing(profile, evidence["host"]) if profile != "lifecycle" else None
            for mode in modes:
                name = profile + "/" + mode
                try:
                    if missing:
                        raise BackendFixtureUnavailable(missing)
                    if profile == "lifecycle":
                        evidence["lanes"][name] = run_lane(tools, junit, binary, reference, child, output,
                                                           evidence["host"], profile, mode, lifecycle_only=True)
                    else:
                        with profile_fixture(profile, child) as (workload, scratch):
                            evidence["lanes"][name] = run_lane(tools, junit, binary, reference, workload,
                                                              output, evidence["host"], profile, mode, scratch)
                            lane = evidence["lanes"][name]
                            if lane["status"] == "passed" and lane.get("positiveBackendAcceptance") is not True:
                                raise AssertionError("Real Linux parity lane lacks a positive observation: " + name)
                except FileNotFoundError as failure:
                    if isinstance(failure, BackendFixtureUnavailable) or support.missing_prerequisite(failure):
                        evidence["lanes"][name] = {"status": "blocked", "classification": "not_run",
                                                   "positiveBackendAcceptance": False, "reason": str(failure)}
                    else:
                        evidence["lanes"][name] = {"status": "failed", "reason": str(failure)}
                except (AssertionError, OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError) as failure:
                    evidence["lanes"][name] = {"status": "failed", "reason": str(failure)}
                finally:
                    sandbox = output / profile / mode / "sandbox"
                    if sandbox.exists():
                        shutil.rmtree(sandbox)
        statuses = {lane["status"] for lane in evidence["lanes"].values()}
        blocked = "blocked" in statuses or (not profiles and scope != "hosted-linux-integration")
        status = 1 if "failed" in statuses else 2 if blocked else 0
        evidence["completeHostLane"] = complete_host_lane(evidence["lanes"])
        return status, evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backend", metavar="{" + ",".join(PROFILES) + "}", help="Explicit partial host lane; omitted runs every required profile")
    parser.add_argument("--mode", metavar="{jvm,native-image}", help="Explicit partial mode; omitted requires JVM and image")
    parser.add_argument("--output", type=Path)
    arguments = parser.parse_args()
    try:
        status, evidence = run(profiles=[arguments.backend] if arguments.backend is not None else None,
                               modes=[arguments.mode] if arguments.mode is not None else None, output=arguments.output, verify_driver=True)
        print(json.dumps({"jarSha256": evidence["jarSha256"], "host": evidence["host"]["runtimeId"],
                          "lanes": evidence["lanes"], "completeHostLane": evidence["completeHostLane"]}, sort_keys=True), flush=True)
        return status
    except FileNotFoundError as failure:
        if support.missing_prerequisite(failure):
            print("BLOCKED Linux parity prerequisite: " + str(failure), file=sys.stderr)
            return 2
        print("FAILED Linux parity: " + str(failure), file=sys.stderr)
        return 1
    except (OSError, ValueError, subprocess.CalledProcessError) as failure:
        print("FAILED Linux parity: " + str(failure), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
