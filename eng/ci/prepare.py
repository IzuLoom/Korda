#!/usr/bin/env python3
"""Provision pinned MXC build inputs without granting backend capabilities.

The CI owner calls prepare() before the existing prerequisite/driver path.
This module selects no checks, changes no isolation policy and publishes nothing.
"""
from __future__ import annotations

import argparse
import contextlib
from email.parser import Parser
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import tomllib
import urllib.error
import urllib.request
import uuid

if os.name != "nt":
    import pwd

ROOT = Path(__file__).resolve().parents[2]
RUST_MANIFEST_SHA256 = "beb6ba4e41c84e9c11c80e6804a007497d0c8ba0810cd403fabc8f4a9c45b1f8"
CYCLONEDX_REPOSITORY = "https://github.com/CycloneDX/cyclonedx-rust-cargo.git"


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def load_native_inputs():
    # CI/Foundation can run before the native owner has delivered any files.
    # Resolve this producer's pinned helpers only for checks that consume them.
    global PINS, command, fetch_source, verify_source
    spec = importlib.util.spec_from_file_location("mxc_preparation_native_source", ROOT / "eng/native/source.py")
    native = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(native)
    PINS, command, fetch_source, verify_source = native.PINS, native.command, native.fetch_source, native.verify_source


def run(arguments, *, environment=None, cwd=ROOT, attempts=1):
    for attempt in range(attempts):
        print("Prepare: " + " ".join(map(str, arguments)), flush=True)
        completed = subprocess.run(list(map(str, arguments)), cwd=cwd, env=environment, check=False)
        if completed.returncode == 0:
            return
        if attempt + 1 == attempts:
            raise subprocess.CalledProcessError(completed.returncode, arguments)
        print("Preparation command failed; retrying after retaining its diagnostics", file=sys.stderr, flush=True)
        time.sleep(attempt + 1)


def download(url, expected, destination):
    if not url.startswith("https://") or len(expected) != 64:
        raise ValueError("Provisioning downloads require HTTPS and an immutable SHA-256")
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_file() and sha256(destination) == expected:
        return destination
    error = None
    for attempt in range(3):
        temporary = destination.with_suffix(destination.suffix + ".partial")
        try:
            print("Downloading verified tool archive: " + url, flush=True)
            with urllib.request.urlopen(url, timeout=60) as response, temporary.open("wb") as output:
                shutil.copyfileobj(response, output)
            if sha256(temporary) != expected:
                raise ValueError("Tool archive SHA-256 differs from its immutable pin: " + url)
            temporary.replace(destination)
            return destination
        except (OSError, ValueError, urllib.error.URLError) as failure:
            error = failure
            temporary.unlink(missing_ok=True)
            print("Download attempt " + str(attempt + 1) + " failed: " + str(failure), file=sys.stderr, flush=True)
            if attempt < 2:
                time.sleep(attempt + 1)
    raise RuntimeError("Pinned download still failed after three attempts: " + str(error))


@contextlib.contextmanager
def archive_directory(archive, work):
    with tempfile.TemporaryDirectory(prefix="unpack-", dir=work) as temporary:
        destination = Path(temporary)
        with tarfile.open(archive) as bundle:
            bundle.extractall(destination, filter="data")
        directories = list(destination.iterdir())
        if len(directories) != 1 or not directories[0].is_dir():
            raise ValueError("Pinned tool archive must have one installation root")
        yield directories[0]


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


def hosted_backend_blockers(requested, lxc_blocker=None):
    """Observe backend prerequisites outside the SDK, once per ordinary hosted package job."""
    from registry import BACKENDS
    blockers = {}
    def probe(profile, command, log=None):
        if log is not None:
            log.unlink(missing_ok=True)
        try:
            result = subprocess.run(command, capture_output=True, text=True, timeout=180,
                                    env=dict(os.environ, LC_ALL="C"))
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
            store = os.environ.get("LXC_PATH") or subprocess.check_output(
                ["lxc-config", "lxc.lxcpath"], text=True).strip()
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
                        subprocess.run(["lxc-destroy", *args, "-f"], check=True, timeout=90)
    return blockers


def rust(tool_root, downloads, host, environment):
    version = PINS["rustVersion"]
    manifest = download("https://static.rust-lang.org/dist/channel-rust-" + version + ".toml",
                        RUST_MANIFEST_SHA256, downloads / ("channel-rust-" + version + ".toml"))
    description = tomllib.loads(manifest.read_text())
    if not description["pkg"]["rust"]["version"].startswith(version + " "):
        raise ValueError("Pinned Rust manifest version differs from the product compiler pin")
    prefix = tool_root / ("rust-" + version)
    windows = host == "x86_64-pc-windows-msvc"
    packages = [(name, host) for name in ("rustc", "cargo", "rust-std")]
    receipts = {}
    for name, target in packages:
        entry = description["pkg"][name]["target"][target]
        archive = download(entry["xz_url"], entry["xz_hash"], downloads / (name + "-" + target + ".tar.xz"))
        receipts[name + "/" + target] = entry["xz_hash"]
        marker = prefix / (".verified-" + name + "-" + target)
        if not marker.is_file() or marker.read_text().strip() != entry["xz_hash"]:
            with archive_directory(archive, tool_root) as expanded:
                if windows:
                    component, = (expanded / "components").read_text().splitlines()
                    if component not in (name, name + "-" + target):
                        raise ValueError("Unexpected Rust component name in the pinned archive: " + component)
                    shutil.copytree(expanded / component, prefix, dirs_exist_ok=True, ignore=shutil.ignore_patterns("manifest.in"))
                else:
                    run(["sh", expanded / "install.sh", "--prefix=" + str(prefix), "--disable-ldconfig"])
            marker.write_text(entry["xz_hash"] + "\n")
    compiler = prefix / "bin" / ("rustc.exe" if windows else "rustc")
    cargo = prefix / "bin" / ("cargo.exe" if windows else "cargo")
    observed = command([compiler, "--version", "--verbose"], env=environment)
    if observed.splitlines()[0].split()[1] != version or "host: " + host not in observed:
        raise RuntimeError("Installed Rust compiler does not match the pinned version and actual host")
    if not any((prefix / "lib/rustlib" / host / "lib").glob("libstd-*.rlib")):
        raise FileNotFoundError("Pinned Rust target standard library is incomplete: " + host)
    return prefix / "bin", {"manifestSha256": RUST_MANIFEST_SHA256, "archives": receipts,
                            "rustc": observed.strip(), "rustcSha256": sha256(compiler), "cargoSha256": sha256(cargo)}


def resolute_sources(path):
    """Preserve the signed system mirror, pockets and snapshot for the native architecture."""
    if not path.is_file():
        return None
    paragraphs = []
    for paragraph in re.split(r"\n[ \t]*\n", path.read_text()):
        paragraph = "\n".join(line for line in paragraph.splitlines() if not line.lstrip().startswith("#")).strip()
        if not paragraph:
            continue
        stanza = Parser().parsestr(paragraph)
        if (stanza.get("Signed-By", "").strip() != "/usr/share/keyrings/ubuntu-archive-keyring.gpg"
                or any(stanza.get(option, "").strip().lower() in {"yes", "true", "1"} for option in
                       ("Trusted", "Allow-Insecure", "Allow-Weak", "Allow-Downgrade-To-Insecure"))):
            return None
        paragraphs.append(stanza.as_string().strip())
    return "\n\n".join(paragraphs) + "\n" if paragraphs else None


def installed_versions(packages, native_arch):
    rows = command(["dpkg-query", "-W", "-f=${Package}:${Architecture}\t${db:Status-Status}\t${Version}\t${Architecture-Variant}\n"])
    versions = {}
    for row in rows.splitlines():
        package, status, version, variant = row.split("\t")
        if status == "installed":
            versions[package] = {"version": version, "architectureVariant": variant or None}
    installed = {}
    for package in packages:
        qualified = [package] if ":" in package else [package + ":" + native_arch, package + ":all"]
        for name in qualified:
            if name in versions:
                installed[package] = versions[name]
                break
    return installed


@contextlib.contextmanager
def apt_inputs(source, privilege):
    # APT reads its mirror+file index with the _apt identity during acquisition.
    # The checkout and even its home-directory ancestor may be owner-only.
    with tempfile.TemporaryDirectory(prefix="korda-mxc-apt-", dir="/var/tmp") as temporary:
        root = Path(temporary)
        active_source = root / source.name
        shutil.copyfile(source, active_source)
        lists = root / "lists"
        lists.mkdir()
        group = str(pwd.getpwnam("_apt").pw_gid)
        run([*privilege, "chgrp", "--", group, root, active_source, lists])
        root.chmod(0o710)
        active_source.chmod(0o640)
        lists.chmod(0o750)
        try:
            yield ["-o", "Dir::State::lists=" + str(lists), "-o", "APT::Update::Error-Mode=any",
                   "-o", "Dir::Etc::sourcelist=" + str(active_source), "-o", "Dir::Etc::sourceparts=-",
                   "-o", "Acquire::Retries=3", "-o", "Acquire::https::Timeout=60"]
        finally:
            # apt creates mode-0700 subdirectories owned by its sandbox user.
            if privilege:
                run([*privilege, "rm", "-rf", "--", lists])


def system_packages(tool_root):
    """Install ordinary native build tools using signed distribution repositories."""
    release = platform.freedesktop_os_release()
    distribution, codename = release.get("ID"), release.get("VERSION_CODENAME")
    if distribution not in {"ubuntu", "debian"} or not codename:
        raise RuntimeError("Automatic package provisioning supports Debian/Ubuntu; another Linux host must supply the same documented tools")
    privilege = [] if os.geteuid() == 0 else ["sudo", "-n"]
    if privilege and not shutil.which("sudo"):
        raise PermissionError("Normal package installation needs available noninteractive package-manager privileges")
    source_list = tool_root / "signed-system-sources.list"
    lines = []
    if distribution == "ubuntu":
        for suite in (codename, codename + "-updates", codename + "-security"):
            mirror = "security" if suite.endswith("-security") else "archive"
            lines.append(f"deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://{mirror}.ubuntu.com/ubuntu {suite} main universe")
    else:
        for suite, endpoint in ((codename, "https://deb.debian.org/debian"),
                                (codename + "-updates", "https://deb.debian.org/debian"),
                                (codename + "-security", "https://security.debian.org/debian-security")):
            lines.append(f"deb [signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] {endpoint} {suite} main")
    source_list.write_text("\n".join(lines) + "\n")
    if distribution == "ubuntu" and codename == "resolute":
        configured = resolute_sources(Path("/etc/apt/sources.list.d/ubuntu.sources"))
        if configured:
            source_list = tool_root / "signed-system.sources"
            source_list.write_text(configured)
    environment = {**os.environ, "DEBIAN_FRONTEND": "noninteractive"}
    packages = ["build-essential", "binutils", "pkg-config", "ca-certificates", "curl", "git", "unzip", "xz-utils",
                "python3-venv", "openssl", "libssl-dev", "zlib1g-dev", "bubblewrap", "slirp4netns", "socat", "wget",
                "lxc", "lxc-templates", "uidmap", "acl", "iproute2", "iptables", "dnsmasq-base"]
    installed = installed_versions(packages, "amd64")
    missing = [package for package in packages if package not in installed]
    print("Already installed system packages: " + json.dumps(installed, sort_keys=True), flush=True)
    if missing:
        with apt_inputs(source_list, privilege) as options:
            run([*privilege, "apt-get", *options, "update"], environment=environment, attempts=2)
            run(["apt-cache", *options, "policy", *packages])
            install = ["--no-install-recommends", "--no-remove", "install", *missing]
            run([*privilege, "apt-get", *options, "--simulate", *install], environment=environment)
            run([*privilege, "apt-get", *options, "-y", "--no-allow-downgrades", *install], environment=environment, attempts=2)
    # Neither sysctl/AppArmor/seccomp settings nor subordinate-id assignments,
    # execution identity, LXC authorization or image capabilities are changed.
    return {"packagesRequested": packages, "packagesAlreadyInstalled": installed, "packagesSelectedForInstall": missing,
            "installed": command(["dpkg-query", "-W", "-f=${binary:Package}\t${Version}\t${Architecture}\n", *packages]).splitlines()}


def tool_source(destination):
    if not destination.exists():
        destination.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="cyclonedx-", dir=destination.parent) as temporary:
            checkout = Path(temporary) / "source"
            command(["git", "init", "--quiet", str(checkout)])
            command(["git", "config", "core.autocrlf", "false"], cwd=checkout)
            if os.name == "nt":
                command(["git", "config", "core.symlinks", "false"], cwd=checkout)
            command(["git", "remote", "add", "origin", CYCLONEDX_REPOSITORY], cwd=checkout)
            run(["git", "fetch", "--depth=1", "origin", PINS["sbom"]["sourceCommit"]], cwd=checkout, attempts=3)
            command(["git", "checkout", "--detach", PINS["sbom"]["sourceCommit"]], cwd=checkout)
            if os.name == "nt":
                # These links all alias the present root LICENSE. Keep them sparse
                # on hosts where an ordinary user cannot materialize symlinks.
                patterns = "/*\n!/cargo-cyclonedx/LICENSE\n!/cyclonedx-bom/LICENSE\n!/cyclonedx-bom-macros/LICENSE\n"
                subprocess.run(["git", "sparse-checkout", "set", "--no-cone", "--stdin"],
                               input=patterns, text=True, cwd=checkout, check=True)
            try:
                checkout.rename(destination)
            except FileExistsError:
                if not destination.is_dir():
                    raise
    if command(["git", "rev-parse", "HEAD"], cwd=destination).strip() != PINS["sbom"]["sourceCommit"]:
        raise ValueError("CycloneDX source checkout is not the exact reviewed commit")
    if command(["git", "status", "--porcelain", "--untracked-files=no"], cwd=destination).strip():
        raise ValueError("CycloneDX source checkout contains tracked modifications")
    return sha256(destination / "Cargo.lock")


def prepare(*, check=None, install_system=False, tool_root=None, source=None, cyclone_source=None):
    if check in {"mxc-ci", "mxc-foundation"}:
        return {}
    load_native_inputs()
    needs_abi = check not in {"mxc-native-build", "mxc-schema"}
    abi_tools = json.loads((ROOT / "eng/generate/abi/tools.json").read_text()) if needs_abi else None
    system, host_cpu = platform.system(), platform.machine().lower()
    runtime = {("Darwin", "arm64"): "macos-aarch64", ("Linux", "x86_64"): "linux-x86_64",
               ("Windows", "amd64"): "windows-x86_64", ("Windows", "x86_64"): "windows-x86_64"}.get((system, host_cpu))
    if runtime is None:
        raise RuntimeError("MXC tool provisioning requires a supported native execution host")
    host_target = PINS["targets"][runtime]
    windows = system == "Windows"
    tool_root = Path(tool_root or os.environ.get("MXC_CI_TOOL_ROOT", ROOT / "target/ci-tools")).resolve()
    tool_root.mkdir(parents=True, exist_ok=True)
    downloads = tool_root / "downloads"
    distribution = {"Windows": platform.win32_ver, "Linux": platform.freedesktop_os_release,
                    "Darwin": lambda: platform.mac_ver()[0]}[system]()
    receipt = {"hostCpu": host_cpu, "distribution": distribution,
               "hostCapabilitiesGranted": False, "status": "preparing"}
    try:
        if install_system and system == "Linux":
            if check == "mxc-schema":
                if not installed_versions(["python3-venv"], "amd64"):
                    privilege = [] if os.geteuid() == 0 else ["sudo", "-n"]
                    run([*privilege, "apt-get", "update"], attempts=2)
                    run([*privilege, "apt-get", "-y", "--no-install-recommends", "--no-remove", "install", "python3-venv"])
            else:
                receipt["systemPackages"] = system_packages(tool_root)
        environment = dict(os.environ)
        source = Path(source or environment.get("MXC_SOURCE_DIR", ROOT / "target/native-source/mxc")).resolve()
        if not source.exists():
            # CI fetches only the fixed commit. Local connected work passes its
            # already connector-materialized source directory instead.
            for attempt in range(3):
                try:
                    fetch_source(source)
                    break
                except RuntimeError as failure:
                    print("Pinned source fetch failed: " + str(failure), file=sys.stderr, flush=True)
                    if attempt == 2:
                        raise
                    # A failed fetch can leave only an uncommitted repository.
                    if (source / ".git").is_dir() and subprocess.run(["git", "rev-parse", "--verify", "HEAD"],
                            cwd=source, capture_output=True).returncode != 0:
                        shutil.rmtree(source)
                    time.sleep(attempt + 1)
        receipt["upstream"] = verify_source(source)
        environment.update(MXC_SOURCE_DIR=str(source), MXC_UPSTREAM_SOURCE=str(source))
        # A venv keeps the fixed schema validator independent of the host Python.
        python_root = tool_root / "python"
        python_bin = python_root / ("Scripts" if windows else "bin")
        python = python_bin / ("python.exe" if windows else "python")
        if not python.is_file():
            run([sys.executable, "-m", "venv", python_root])
        run([python, "-m", "pip", "install", "--disable-pip-version-check", "--requirement", ROOT / "eng/native/requirements.txt"], attempts=3)
        environment["PATH"] = str(python_bin) + os.pathsep + environment["PATH"]
        # Existing task drivers use their interpreter for imports. Expose only
        # this explicit venv's pinned third-party packages to that interpreter.
        site = command([python, "-c", "import sysconfig; print(sysconfig.get_path('purelib'))"]).strip()
        environment["PYTHONPATH"] = site + (os.pathsep + environment["PYTHONPATH"] if environment.get("PYTHONPATH") else "")
        receipt["pythonPackages"] = command([python, "-m", "pip", "freeze"]).splitlines()
        if check == "mxc-schema":
            receipt["status"] = "prepared"
            return {key: value for key, value in environment.items() if os.environ.get(key) != value}
        environment["CARGO_HOME"] = str(Path(environment.get("CARGO_HOME", tool_root / "cargo-home")).resolve())
        compiler, receipt["rust"] = rust(tool_root, downloads, host_target, environment)
        environment["PATH"] = str(compiler) + os.pathsep + environment["PATH"]
        cargo = compiler / ("cargo.exe" if windows else "cargo")
        cpus = len(os.sched_getaffinity(0)) if system == "Linux" else os.cpu_count() or 1
        environment.setdefault("CARGO_BUILD_JOBS", str(min(8, cpus)))
        cyclone_source = Path(cyclone_source or environment.get("MXC_CYCLONEDX_SOURCE", ROOT / "target/native-source/cyclonedx")).resolve()
        receipt["cyclonedxLockSha256"] = tool_source(cyclone_source)
        environment.update({"MXC_CYCLONEDX_SOURCE": str(cyclone_source),
                            "MXC_CYCLONEDX_TARGET_DIR": str(tool_root / "cyclonedx-target")})
        # SBOM generation reads offline metadata for the full upstream workspace on Darwin.
        restriction = [] if system == "Darwin" else ["--target", host_target]
        run([cargo, "fetch", "--locked", "--manifest-path", source / "src/Cargo.toml", *restriction],
            environment=environment, attempts=3)
        run([cargo, "fetch", "--locked", "--manifest-path", cyclone_source / "Cargo.toml", "--target", host_target],
            environment=environment, attempts=3)
        if receipt["upstream"] != verify_source(source) or receipt["cyclonedxLockSha256"] != tool_source(cyclone_source):
            raise AssertionError("Dependency provisioning changed pinned source or lock bytes")
        if needs_abi:
            cbindgen_root = tool_root / ("cbindgen-" + abi_tools["cbindgen"])
            cbindgen = cbindgen_root / "bin" / ("cbindgen.exe" if windows else "cbindgen")
            if environment.get("CBINDGEN"):
                cbindgen = Path(environment["CBINDGEN"]).resolve(strict=True)
            elif not cbindgen.is_file():
                run([cargo, "install", "cbindgen", "--version", abi_tools["cbindgen"], "--locked", "--root", cbindgen_root],
                    environment=environment, attempts=2)
            if command([str(cbindgen), "--version"]).strip() != "cbindgen " + abi_tools["cbindgen"]:
                raise ValueError("Installed cbindgen version differs from its pin")
            environment["CBINDGEN"] = str(cbindgen)
            receipt["cbindgenSha256"] = sha256(cbindgen)
            extractor = abi_tools["jextract"]
            extractor = extractor.get(runtime, extractor)
            if environment.get("JEXTRACT_ARCHIVE"):
                archive = Path(environment["JEXTRACT_ARCHIVE"]).resolve(strict=True)
                if sha256(archive) != extractor["sha256"]:
                    raise ValueError("Supplied jextract archive SHA-256 differs from its immutable pin")
            else:
                archive = download(extractor["url"], extractor["sha256"], downloads / "jextract.tar.gz")
            extract_root = tool_root / "jextract-25"
            jextract = extract_root / "bin" / ("jextract.bat" if windows else "jextract")
            if environment.get("JEXTRACT"):
                jextract = Path(environment["JEXTRACT"]).resolve(strict=True)
            elif not jextract.is_file():
                with archive_directory(archive, tool_root) as expanded:
                    shutil.copytree(expanded, extract_root, dirs_exist_ok=True, symlinks=True)
            environment.update({"JEXTRACT": str(jextract), "JEXTRACT_ARCHIVE": str(archive)})
        if needs_abi:
            probe = tool_root / "abi-tool-probe"
            run([sys.executable, ROOT / "eng/generate/abi/generate.py", "--source", source,
                 "--output", probe / "generated", "--native-output", probe / "native"], environment=environment)
            receipt["jextractProbe"] = json.loads((probe / "native/descriptors.json").read_text())
            receipt["jextractExecution"] = "native " + host_cpu
        receipt["status"] = "prepared"
        return {key: value for key, value in environment.items() if os.environ.get(key) != value}
    except BaseException as failure:
        receipt["status"] = "failed"
        receipt["errorType"] = type(failure).__name__
        receipt["error"] = str(failure)
        raise
    finally:
        (tool_root / "preparation.json").write_text(json.dumps(receipt, sort_keys=True, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check")
    parser.add_argument("--install-system", action="store_true")
    parser.add_argument("--tool-root", type=Path)
    parser.add_argument("--source", type=Path)
    parser.add_argument("--cyclonedx-source", type=Path)
    parser.add_argument("--environment-file", type=Path, required=True)
    arguments = parser.parse_args()
    try:
        environment = prepare(check=arguments.check, install_system=arguments.install_system, tool_root=arguments.tool_root,
                              source=arguments.source, cyclone_source=arguments.cyclonedx_source)
        arguments.environment_file.parent.mkdir(parents=True, exist_ok=True)
        arguments.environment_file.write_text(json.dumps(environment, sort_keys=True, indent=2) + "\n")
        print("MXC build inputs prepared; backend capability remains the task driver's observed gate")
        return 0
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as failure:
        print("FAILED MXC preparation: " + str(failure), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
