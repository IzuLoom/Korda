"""Run one explicit MXC product check and verify its host prerequisites."""

import argparse
import contextlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import uuid

if os.name != "nt":
    import pwd

DATA = json.loads(Path(__file__).with_name("tasks.json").read_text(encoding="utf-8"))
BACKENDS = DATA["backends"]
CHECKS = DATA["tasks"]
MACHINES = DATA["machines"]

ROOT = Path(__file__).resolve().parents[2]


def command_for(name, root=ROOT, *, machine=None, separate_consumers=False):
    if name not in CHECKS:
        raise ValueError(f"Unknown check: {name}")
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
    if name not in CHECKS:
        raise ValueError(f"Unknown check: {name}")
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


def prerequisites(name, machine):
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
        if not shutil.which("openssl"):
            raise FileNotFoundError("OpenSSL 3 prerequisite probe requires the openssl executable")
        result = subprocess.run(["openssl", "version"], capture_output=True, text=True)
        if result.returncode or not re.match(rf"OpenSSL {required['openssl_major']}\.", result.stdout):
            raise FileNotFoundError(f"Machine {machine} requires a usable OpenSSL {required['openssl_major']} installation")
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


def execute(name, root=ROOT, *, machine=None, current_linux=False, unprivileged_lxc_blocker=None,
            hosted_blockers=None, observe_driver=None, separate_consumers=False, environment=None):
    def before_driver(status, reason):
        print(f"{'BLOCKED' if status == 2 else 'FAILED'} {name}: {reason}", file=sys.stderr, flush=True)
        if observe_driver is not None:
            observe_driver({"started": False, "reason": reason})
        return status

    try:
        machine = selected_machine(name, machine)
        command = command_for(name, root, machine=machine, separate_consumers=separate_consumers)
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
        environment = dict(os.environ if environment is None else environment)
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


def delegated_range(path, username, uid):
    """Return the largest assigned contiguous range, up to one standard container map."""
    selected = None
    if path.is_file():
        for line in path.read_text().splitlines():
            fields = line.split(":")
            if (len(fields) == 3 and fields[0] in (username, str(uid))
                    and fields[1].isdigit() and fields[2].isdigit() and int(fields[2]) > 0):
                count = min(int(fields[2]), 65536)
                if selected is None or count > selected[1]:
                    selected = int(fields[1]), count
    return selected


@contextlib.contextmanager
def hosted_lxc_profile():
    """Prepare a no-network test default in an otherwise unconfigured hosted runner account."""
    if os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted" or os.geteuid() == 0 or not shutil.which("lxc-config"):
        yield {}, None
        return
    config = Path(subprocess.check_output(["lxc-config", "lxc.default_config"], text=True).strip())
    if config.exists():
        store = os.environ.get("LXC_PATH") or subprocess.check_output(["lxc-config", "lxc.lxcpath"], text=True).strip()
        yield {"LXC_PATH": store}, None
        return
    uid = os.geteuid()
    username = pwd.getpwuid(uid).pw_name
    user_base = delegated_range(Path("/etc/subuid"), username, uid)
    group_base = delegated_range(Path("/etc/subgid"), username, uid)
    if user_base is None or group_base is None:
        yield {}, f"No existing subordinate user/group mapping for {username} in /etc/subuid and /etc/subgid"
        return
    config_home = Path.home() / ".config/lxc"
    if config != config_home / "default.conf":
        yield {}, "No per-user LXC default configuration at " + str(config)
        return
    config_home.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="korda-mxc-lxc-", dir="/var/tmp") as temporary:
        storage = Path(temporary)
        storage.chmod(0o711)  # The assigned container UID needs search permission.
        # These jobs attach one-shot workloads. Keep PID 1 alive while their
        # filesystem policy overlays paths normally used to boot systemd.
        content = (f"lxc.idmap = u 0 {user_base[0]} {user_base[1]}\n"
                   f"lxc.idmap = g 0 {group_base[0]} {group_base[1]}\n"
                   "lxc.net.0.type = empty\nlxc.init.cmd = /usr/bin/sleep infinity\n")
        with config.open("x") as created:
            created.write(content)
        try:
            # The pinned engine passes its LXC_PATH to every LXC command with -P.
            yield {"LXC_PATH": str(storage), "MXC_TEST_LXC_ROOT_UID": str(user_base[0])}, None
        finally:
            if config.is_file() and config.read_text() == content:
                config.unlink()


def namespace_denial(diagnostic):
    """Identify a permission error at the actual OS namespace or ID mapping operation."""
    for line in diagnostic.splitlines():
        if re.search(r"no permissions to create (?:a )?new namespace", line, re.I):
            return line.strip()
        if (re.search(r"RTM_NEWADDR|NETLINK_ROUTE|[gu]id_map|new[gu]idmap|"
                      r"\b(?:unshare|clone_newuser|user namespace|clone child process)\b", line, re.I)
                and re.search(r"operation not permitted|permission denied", line, re.I)):
            return line.strip()
    return None


def hosted_backend_blockers(requested, lxc_blocker=None, *, environment=None):
    """Observe kernel and LXC prerequisites outside the SDK."""
    environment = os.environ if environment is None else environment
    blockers = {}
    def probe(profile, command, log=None):
        if log is not None:
            log.unlink(missing_ok=True)
        try:
            result = subprocess.run(command, capture_output=True, text=True, timeout=180,
                                    env=dict(environment, LC_ALL="C"))
        except subprocess.TimeoutExpired:
            print(f"Host probe {command[0]} timed out; the real test will run", file=sys.stderr, flush=True)
            return False
        if result.returncode == 0:
            print(f"Host prerequisite {profile}: {command[0]} exited 0", flush=True)
            return True
        diagnostic = result.stderr + "\n" + result.stdout
        if log is not None and log.is_file():
            diagnostic += "\n" + log.read_text(errors="replace")
        reason = namespace_denial(diagnostic)
        if reason:
            blockers[profile] = f"{command[0]} exited {result.returncode}: {reason}"
        else:
            print(f"Host probe {command[0]} exited {result.returncode}: {diagnostic[-1800:]}; "
                  "the real test will run", file=sys.stderr, flush=True)
        return False

    if "bubblewrap" in requested and shutil.which("bwrap"):
        probe("bubblewrap", ["bwrap", "--unshare-user", "--unshare-net", "--ro-bind", "/", "/",
                             "--", "/usr/bin/true"])
    profile = "lxc-unprivileged"
    if profile in requested and os.geteuid() != 0:
        if lxc_blocker:
            blockers[profile] = lxc_blocker
        elif all(shutil.which(tool) for tool in BACKENDS[profile]["commands"]):
            store = environment.get("LXC_PATH") or subprocess.check_output(
                ["lxc-config", "lxc.lxcpath"], text=True, env=environment).strip()
            name = "korda-mxc-probe-" + uuid.uuid4().hex
            args = ["-P", store, "-n", name]
            # Match the pinned MXC default LXC template, release and no-network profile.
            with tempfile.TemporaryDirectory(prefix="korda-mxc-lxc-log-") as directory:
                log = Path(directory) / "lxc.log"
                try:
                    if probe(profile, ["lxc-create", *args, "-l", "DEBUG", "-o", str(log),
                                       "-t", "download", "--", "-d", "debian", "-r", "bookworm", "-a", "amd64"], log):
                        if probe(profile, ["lxc-start", *args, "-l", "DEBUG", "-o", str(log),
                                           "-s", "lxc.net.0.type=empty", "-d"], log):
                            probe(profile, ["lxc-attach", *args, "--", "/bin/true"])
                finally:
                    if (Path(store) / name).exists():
                        subprocess.run(["lxc-destroy", *args, "-f"], check=True, timeout=90, env=environment)
    return blockers


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("task", choices=sorted(CHECKS))
    parser.add_argument("--hosted", action="store_true", help="Observe and report hosted Linux backend availability")
    parser.add_argument("--separate-consumers", action="store_true",
                        help="Leave AOT and Kotlin to their separate product checks when applicable")
    arguments = parser.parse_args()
    try:
        options = {"separate_consumers": arguments.separate_consumers}
        if not arguments.hosted:
            return execute(arguments.task, **options)
        if platform.system() != "Linux":
            parser.error("--hosted is a Linux validation profile")
        requested = set(CHECKS[arguments.task]["backends"])
        # Compatibility starts additional tests using this same environment.
        if arguments.task == "mxc-compatibility":
            requested.update(CHECKS["mxc-aot"]["backends"])
        profile = hosted_lxc_profile() if "lxc-unprivileged" in requested else contextlib.nullcontext(({}, None))
        with profile as (variables, blocker):
            environment = {**os.environ, **variables}
            blockers = hosted_backend_blockers(requested, blocker, environment=environment)
            return execute(arguments.task, current_linux=True, unprivileged_lxc_blocker=blocker,
                           hosted_blockers=blockers, environment=environment, **options)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"FAILED {arguments.task}: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
