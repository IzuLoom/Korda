"""Real artifact, host and tool preparation shared by Linux and performance gates."""
from __future__ import annotations

import hashlib
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import platform
import shutil
import socket
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[3]
MODULE = "io.github.izuloom.korda.mxc"
sys.path.insert(0, str(ROOT / "eng/native"))
from runtimes import LINUX, RUNTIME_SETS, library_name

HOST_PREREQUISITE = "A Linux x86_64 execution host is required"


def missing_prerequisite(error):
    """Recognize the explicit host and Java tool preflights used by integration checks."""
    if not isinstance(error, FileNotFoundError) or len(error.args) != 1:
        return False
    return error.args[0] in (HOST_PREREQUISITE, "Required Java 25 tool is unavailable: java",
                             "Required Java 25 tool is unavailable: javac",
                             "Required Java 25 tool is unavailable: native-image")


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def java_support():
    spec = importlib.util.spec_from_file_location("mxc_acceptance_tools", ROOT / "tests/api/support.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def host():
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        raise FileNotFoundError(HOST_PREREQUISITE)
    result = {"system": platform.system(), "cpu": platform.machine(), "runtimeId": LINUX,
              "kernel": platform.release(), "libc": list(platform.libc_ver()),
              "distribution": platform.freedesktop_os_release(), "loadAverage": list(os.getloadavg()),
              "euid": os.geteuid()}
    result["processSecurity"] = [line for line in Path("/proc/self/status").read_text().splitlines()
                                 if line.startswith(("CapEff:", "Seccomp:", "Seccomp_filters:", "NoNewPrivs:"))]
    result["tools"] = {}
    read_end, write_end = os.pipe()
    try:
        result["defaultPipeCapacity"] = fcntl.fcntl(read_end, fcntl.F_GETPIPE_SZ)
    finally:
        os.close(read_end)
        os.close(write_end)
    for tool in ("bwrap", "slirp4netns", "lxc-start", "lxc-stop", "lxc-attach", "lxc-create", "lxc-destroy", "openssl"):
        executable = shutil.which(tool)
        if executable:
            version = subprocess.run([executable, "version" if tool == "openssl" else "--version"],
                                     capture_output=True, text=True, timeout=10)
            result["tools"][tool] = {"path": executable, "version": (version.stdout + version.stderr).strip()[:2048], "exit": version.returncode}
        else:
            result["tools"][tool] = None
    try:
        with socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, socket.NETLINK_ROUTE):
            result["netlinkRoute"] = {"available": True}
    except OSError as error:
        result["netlinkRoute"] = {"available": False, "errno": error.errno, "reason": str(error)}
    for name, path in (("userNamespaceLimit", "/proc/sys/user/max_user_namespaces"),
                       ("apparmorEnabled", "/sys/module/apparmor/parameters/enabled"),
                       ("cpuGovernor", "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor")):
        try:
            result[name] = Path(path).read_text().strip()
        except OSError as error:
            result[name] = "unavailable: " + str(error)
    return result


def backend_missing(profile, machine):
    required = ["bwrap"] if profile == "bubblewrap" else ["lxc-start", "lxc-stop", "lxc-attach", "lxc-create", "lxc-destroy"]
    missing = [name for name in required if machine["tools"].get(name) is None]
    if missing:
        return "Missing backend executables: " + ", ".join(missing)
    if profile == "lxc-privileged" and machine["euid"] != 0:
        return "The privileged LXC network profile requires its explicitly provisioned privileged host"
    if profile == "lxc-unprivileged" and machine["euid"] == 0:
        return "The unprivileged LXC profile requires an unprivileged execution identity"
    return None


def candidate(output):
    tools = java_support()
    jar, classpath = tools.sdk()
    machine = host()
    fingerprint = digest(jar)
    expected = os.environ.get("MXC_CANDIDATE_SHA256")
    if expected and expected != fingerprint:
        raise AssertionError("Candidate main-JAR SHA-256 changed between CPU/mode lanes")
    output.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise AssertionError("Duplicate entries in the candidate product JAR")
        inventory = {}
        packaged = {name.split("/")[2] for name in names
                    if name.startswith("META-INF/korda-mxc/") and name.endswith("/runtime.json")}
        if LINUX not in packaged or packaged - set(RUNTIME_SETS["all"]):
            raise AssertionError("Missing matching Linux runtime or unexpected runtime family")
        for runtime in sorted(packaged):
            prefix = "META-INF/korda-mxc/" + runtime + "/"
            raw = archive.read(prefix + "runtime.json")
            manifest = json.loads(raw)
            if manifest["runtimeId"] != runtime or manifest["nativeVersion"] != "1.1.0" or manifest["upstreamCommit"] != "c66201839d63cae2239db5e92f1f1d6076cf5181":
                raise AssertionError("Candidate runtime identity differs from the reviewed engine")
            for entry in manifest["files"]:
                if hashlib.sha256(archive.read(prefix + entry["path"])).hexdigest() != entry["sha256"]:
                    raise AssertionError("Candidate native resource hash mismatch")
            inventory[runtime] = {"manifestSha256": hashlib.sha256(raw).hexdigest(),
                                  "uncompressedBytes": sum(info.file_size for info in archive.infolist() if info.filename.startswith(prefix)),
                                  "compressedBytes": sum(info.compress_size for info in archive.infolist() if info.filename.startswith(prefix)),
                                  "nativeBytes": archive.getinfo(prefix + "native/" + library_name(runtime)).file_size}
        selected = machine["runtimeId"]
        contents = archive.read("META-INF/korda-mxc/" + selected + "/native/libmxc_ffi.so")
        library_hash = hashlib.sha256(contents).hexdigest()
        reference = output / (library_hash + "-libmxc_ffi.so")
        # An existing process may still have this library mapped. Each writer
        # publishes a complete inode, and different builds have different paths.
        if not reference.is_file() or digest(reference) != library_hash:
            with tempfile.NamedTemporaryFile(dir=output, delete=False) as temporary:
                try:
                    temporary.write(contents)
                    temporary.flush()
                    os.replace(temporary.name, reference)
                finally:
                    Path(temporary.name).unlink(missing_ok=True)
    return tools, jar, classpath, reference, {"jarSha256": fingerprint, "mainJarBytes": jar.stat().st_size,
                                             "runtimeFamilies": inventory, "host": machine}


def workload(output):
    output.mkdir(parents=True, exist_ok=True)
    binary = output / "workload"
    subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-pthread",
                    str(ROOT / "tests/integration/parity/workload.c"), "-o", str(binary)], check=True)
    return binary


def selected_cache(cache, runtime):
    namespace = cache / "izuloom/korda-mxc/v1"
    found = {path.name for version in namespace.iterdir() for path in version.iterdir() if path.is_dir()}
    if found != {runtime}:
        raise AssertionError("SDK extracted an unselected runtime family: " + str(found))


def environment(output, profile):
    output.mkdir(parents=True, exist_ok=True, mode=0o700)
    cache, temporary = output / "cache", output / "native-temporary"
    cache.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary.mkdir(parents=True, exist_ok=True, mode=0o700)
    read_end, write_end = os.pipe()
    try:
        capacity = fcntl.fcntl(read_end, fcntl.F_GETPIPE_SZ)
    finally:
        os.close(read_end)
        os.close(write_end)
    return dict(os.environ, XDG_CACHE_HOME=str(cache), TMPDIR=str(temporary), MXC_TEST_BACKEND=profile,
                MXC_TEST_PIPE_CAPACITY=str(capacity))
