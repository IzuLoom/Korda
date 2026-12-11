"""Execute the registered task-owned drivers; unavailable required gates fail closed."""

import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import unittest

from registry import BACKENDS, CHECKS, MACHINES

ROOT = Path(__file__).resolve().parents[2]


def command_for(name, root=ROOT, *, machine=None, separate_consumers=False):
    if name not in CHECKS:
        raise ValueError(f"Unknown check: {name}")
    if name == "mxc-ci":
        tests = root / "eng/ci/tests"
        if not tests.is_dir():
            raise FileNotFoundError("Required CI self-test directory is unavailable: eng/ci/tests")
        suite = unittest.TestLoader().discover(str(tests), pattern="test_*.py", top_level_dir=str(tests))
        if suite.countTestCases() == 0:
            raise FileNotFoundError("Required CI self-test suite is empty")
        return [sys.executable, "-m", "unittest", "discover", "-s", "eng/ci/tests", "-v"]
    arguments = []
    driver = CHECKS[name]["driver"]
    if machine in {"macos-aarch64", "windows-x86_64"}:
        if name == "mxc-packaging":
            arguments = ["--runtime-set", machine.split("-", 1)[0]]
            if separate_consumers:
                arguments.append("--separate-consumers")
        elif name == "mxc-consumers":
            arguments = ["--kotlin-runtime"]
    if not (root / driver).is_file():
        raise FileNotFoundError(f"Required task-owned driver is unavailable: {driver}")
    return [sys.executable, driver, *arguments]


def selected_machine(name, requested=None):
    profiles = CHECKS[name]["machines"]
    if requested is not None and requested != "linux":
        if requested not in profiles:
            raise ValueError(f"Machine {requested} is not registered for {name}")
        return requested
    system = "Linux" if requested == "linux" else platform.system()
    if system == "Linux" and "linux" in profiles:
        return "linux"
    cpu = platform.machine().lower()
    cpu = {"amd64": "x86_64", "arm64": "aarch64"}.get(cpu, cpu)
    matches = [profile for profile in profiles if MACHINES[profile]["system"] == system
               and MACHINES[profile].get("cpu") == cpu]
    if len(matches) != 1:
        raise FileNotFoundError(f"{name} requires a matching registered native CPU and OS; observed {system} {cpu}")
    return matches[0]


def prerequisites(name, machine, *, verify_tools=True):
    required = MACHINES[machine]
    if platform.system() != required["system"]:
        raise FileNotFoundError(f"The registered MXC execution host must be {required['system']}")
    if "cpu" in required:
        cpu = platform.machine().lower()
        cpu = {"amd64": "x86_64", "arm64": "aarch64"}.get(cpu, cpu)
        if cpu != required["cpu"]:
            raise FileNotFoundError(f"Machine {machine} requires matching CPU {required['cpu']}; observed {cpu}. Cross-builds do not satisfy execution.")
        if required["system"] != "Linux":
            return {}
        # Ubuntu is an example runner. The task driver verifies the produced
        # binary's actual dependencies on this matching-CPU Linux host.
        libc = platform.libc_ver()
        if libc[0] != required["libc"]:
            raise FileNotFoundError(f"Machine {machine} uses a GNU runtime; observed libc {libc}")
        try:
            release = platform.freedesktop_os_release()
        except OSError:
            release = {}
        print("Linux execution host: " + json.dumps({"distribution": release.get("ID", "unknown"),
              "distribution_version": release.get("VERSION_ID", "unknown"), "kernel": platform.release(),
              "cpu": cpu, "libc": libc}, sort_keys=True), flush=True)
        if not verify_tools:
            return
        if not shutil.which("openssl"):
            raise FileNotFoundError("OpenSSL 3 prerequisite probe requires the openssl executable")
        result = subprocess.run(["openssl", "version"], capture_output=True, text=True)
        if result.returncode or not re.match(rf"OpenSSL {required['openssl_major']}\.", result.stdout):
            raise FileNotFoundError(f"Machine {machine} requires a usable OpenSSL {required['openssl_major']} installation")
    if not verify_tools:
        return
    profiles = CHECKS[name]["backends"]
    missing = {}
    for profile in profiles:
        absent = [command for command in BACKENDS[profile]["commands"] if not shutil.which(command)]
        if absent:
            missing[profile] = absent
            print(f"BLOCKED {profile}: missing {', '.join(absent)}", file=sys.stderr, flush=True)
    if profiles and len(missing) == len(profiles):
        raise FileNotFoundError("Every requested backend lacks required tools")
    return missing


def execute(name, root=ROOT, *, machine=None, prepare_inputs=False, install_system=False, current_linux=False,
            unprivileged_lxc_blocker=None, hosted_blockers=None, observe_driver=None, separate_consumers=False):
    def before_driver(status, reason):
        print(f"{'BLOCKED' if status == 2 else 'FAILED'} {name}: {reason}", file=sys.stderr, flush=True)
        if observe_driver is not None:
            observe_driver({"started": False, "reason": reason})
        return status

    try:
        machine = selected_machine(name, machine)
        command = command_for(name, root, machine=machine, separate_consumers=separate_consumers)
        overrides = {}
        if prepare_inputs:
            prerequisites(name, machine, verify_tools=False)
            try:
                from prepare import prepare
                overrides = prepare(check=name, install_system=install_system)
            except PermissionError as error:
                return before_driver(2, "build-input provisioning permission: " + str(error))
            except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
                return before_driver(1, "build-input provisioning: " + str(error))
        missing = prerequisites(name, machine)
        requested = CHECKS[name]["backends"]
        deferred = {}
        hosted = current_linux and hosted_blockers is not None
        scope = "hosted-linux-integration" if hosted else "local-linux-integration" if current_linux else "full"
        if current_linux and requested:
            uid = os.geteuid()
            for profile in requested:
                if profile in missing:
                    deferred[profile] = "Missing executables: " + ", ".join(missing[profile])
                elif profile == "lxc-unprivileged" and unprivileged_lxc_blocker:
                    deferred[profile] = unprivileged_lxc_blocker
                elif profile == "lxc-privileged" and uid != 0:
                    deferred[profile] = f"Privileged LXC network tests require a provisioned root identity; euid={uid}"
                elif profile == "lxc-unprivileged" and uid == 0:
                    deferred[profile] = "Unprivileged LXC requires a mapped non-root identity; euid=0"
                elif hosted and profile in hosted_blockers:
                    deferred[profile] = hosted_blockers[profile]
            if deferred:
                print("Deferred current-host cases: " + json.dumps(deferred, sort_keys=True), flush=True)
        profiles = [profile for profile in requested if profile not in missing and profile not in deferred]
        if requested and not profiles and not hosted:
            raise FileNotFoundError("No applicable backend remains for the requested behavior")
        environment = dict(os.environ, **overrides)
        environment.update(MXC_CI_MACHINE=machine,
                           MXC_CI_MACHINE_REQUIREMENTS=json.dumps(MACHINES[machine], sort_keys=True),
                           MXC_CI_BACKEND_PROFILES=json.dumps(profiles),
                           MXC_CI_DEFERRED_PROFILES=json.dumps(deferred, sort_keys=True),
                           MXC_CI_LXC_PROVISIONING_RESULT=unprivileged_lxc_blocker or "",
                           MXC_CI_HOSTED_BACKEND_BLOCKERS=json.dumps(hosted_blockers or {}, sort_keys=True),
                           MXC_CI_VALIDATION_PROFILE=scope,
                           MXC_CI_SAME_MAIN_JAR_REQUIRED=str(CHECKS[name]["same_main_jar"]).lower())
        code = subprocess.run(command, cwd=root, env=environment).returncode
    except FileNotFoundError as exc:
        return before_driver(2, str(exc))
    if observe_driver is not None:
        observe_driver({"started": True, "driverExit": code, "validationProfile": scope,
                        "selectedBackends": profiles, "deferredBackends": deferred,
                        "missingBackendCommands": missing})
    if code:
        print(f"{'BLOCKED' if code == 2 else 'FAILED'} {name}: driver exited {code}", file=sys.stderr, flush=True)
        return 2 if code == 2 else 1
    if missing and (hosted or not current_linux):
        print(f"BLOCKED {name}: available profiles completed; pending {', '.join(missing)}", file=sys.stderr, flush=True)
        return 2
    if hosted and deferred:
        print(f"Completed {name} ({machine}) on hosted CI; local evidence required for: "
              + ", ".join(deferred), flush=True)
    else:
        print(f"PASSED {name} ({machine}): task-owned driver completed", flush=True)
    return 0
