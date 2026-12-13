#!/usr/bin/env python3
"""Build the pinned MXC engine and stage its complete runtime inventory."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import platform
import re
import shlex
import shutil
import subprocess
import sys
import tempfile

from dependencies import collect_notices, production_metadata
from elf import inspect_elf
from macho import inspect_macho
from pe import inspect_pe
from runtimes import LINUX, MACOS, WINDOWS, host_runtime, library_name
from smoke import smoke
from source import ROOT, PINS, canonical_abi, command, effective_version, fetch_source, sha256, source_root, verify_source


def source_date_epoch() -> int:
    value = os.environ.get("SOURCE_DATE_EPOCH") or command(
        ["git", "show", "-s", "--format=%ct", "HEAD"], cwd=ROOT).strip()
    if not value.isdecimal():
        raise RuntimeError("SOURCE_DATE_EPOCH must be a nonnegative integer")
    return int(value)


def msvc_toolchain(cc_executable: str) -> tuple[dict, dict]:
    linker, resource = shutil.which("link.exe"), shutil.which("rc.exe")
    if (Path(cc_executable).name.lower() != "cl.exe" or linker is None or resource is None or
            Path(linker).parent != Path(cc_executable).parent):
        raise RuntimeError("Activate the x64 MSVC developer environment with the Windows SDK")
    options = {"CARGO_TARGET_X86_64_PC_WINDOWS_MSVC_LINKER": linker, "RC_PATH": resource, "VSLANG": "1033"}
    for name in ("CL", "_CL_", "LINK", "_LINK_", "CARGO_TARGET_X86_64_PC_WINDOWS_MSVC_LINKER", "RC_PATH"):
        if os.environ.get(name) and os.environ[name] != options.get(name):
            raise RuntimeError("Unreviewed MSVC toolchain override: " + name)
    identity = {"linkerExecutable": linker, "linkerExecutableSha256": sha256(Path(linker)),
                "resourceCompilerExecutable": resource, "resourceCompilerExecutableSha256": sha256(Path(resource))}
    return options, identity


def compiler_environment(source: Path, target_dir: Path, epoch: int, target: str | None = None) -> tuple[dict, dict]:
    """Pin Cargo's actual compiler and remove physical producer paths."""
    forbidden = {"RUSTC", "CARGO_BUILD_RUSTC", "RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER",
                 "CARGO_BUILD_RUSTC_WRAPPER", "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER",
                 "RUSTC_BOOTSTRAP", "RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS", "CARGO_BUILD_RUSTFLAGS",
                 "HOST_CFLAGS", "TARGET_CFLAGS", "HOST_CXXFLAGS", "TARGET_CXXFLAGS",
                 "HOST_CC", "TARGET_CC", "HOST_CXX", "TARGET_CXX"}
    for name, value in os.environ.items():
        if value and (name in forbidden or name.startswith("CARGO_PROFILE_RELEASE_")
                      or (name.startswith("CARGO_TARGET_") and name.endswith("_RUSTFLAGS"))
                      or name == "CFLAGS" or name == "CXXFLAGS"
                      or name.startswith("CFLAGS_") or name.startswith("CXXFLAGS_")
                      or (name.startswith(("CC_", "CXX_")) and "-" in name)):
            raise RuntimeError("Unreviewed native compiler override: " + name)
    selected = shutil.which("rustc")
    if selected is None:
        raise RuntimeError("Pinned Rust compiler is not on PATH")
    # Preserve argv[0] while querying a normal rustup proxy, then pin the actual
    # compiler inside its reported sysroot. Resolving the proxy symlink itself
    # would instead invoke the rustup dispatcher under the wrong basename.
    rustc = command([selected, "--version", "--verbose"])
    if rustc.splitlines()[0].split()[1] != PINS["rustVersion"]:
        raise RuntimeError("Native build requires pinned Rust " + PINS["rustVersion"])
    sysroot = Path(command([selected, "--print", "sysroot"]).strip())
    if not sysroot.is_absolute():
        raise RuntimeError("The selected Rust compiler reported a relative sysroot")
    rustc_path = str((sysroot / "bin" / ("rustc.exe" if os.name == "nt" else "rustc")).resolve())
    if command([rustc_path, "--version", "--verbose"]) != rustc:
        raise RuntimeError("The selected Rust proxy differs from its actual sysroot compiler")
    rust_host = next(row.split(": ", 1)[1] for row in rustc.splitlines() if row.startswith("host: "))
    target = target or rust_host
    if target not in PINS["targets"].values():
        raise RuntimeError("Unreviewed native compiler target: " + target)
    windows = target == PINS["targets"][WINDOWS]
    cc_key = "CC_" + target.replace("-", "_")
    cc_choice = os.environ.get(cc_key) or os.environ.get("CC")
    if cc_choice is None and target != rust_host:
        raise RuntimeError("Cross construction requires an explicit " + cc_key + " compiler")
    cc_arguments = [(cc_choice or "cl.exe").strip('"')] if windows else shlex.split(cc_choice or "cc")
    if len(cc_arguments) != 1:
        raise RuntimeError("The approved C compiler must be one executable; record target options in its reviewed configuration")
    cc_executable = shutil.which(cc_arguments[0])
    if cc_executable is None:
        raise RuntimeError("The selected C compiler executable is missing")
    toolchain_options, toolchain_identity = msvc_toolchain(cc_executable) if windows else ({}, {})
    if windows:
        cc_query = subprocess.run([cc_executable, "/?"], env={**os.environ, **toolchain_options},
                                  encoding="utf-8", errors="replace", stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, check=True).stdout
        cc_version = next((line for line in cc_query.splitlines() if "Compiler Version" in line), None)
        if cc_version is None or not cc_version.rstrip().endswith(" for x64"):
            raise RuntimeError("cl.exe did not report an x64 compiler version")
    else:
        cc_version = command([cc_executable, "--version"]).splitlines()[0]
    cargo_home = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")).resolve()
    remap = [(source.resolve(), "/mxc/source"), (cargo_home, "/mxc/cargo"),
             (target_dir.resolve(), "/mxc/target")]
    remap_flags = [(str(path), logical) for path, logical in remap]
    if windows:
        remap_flags += [(path.as_posix(), logical) for path, logical in remap]
    flags = ["--remap-path-prefix=" + physical + "=" + logical for physical, logical in remap_flags]
    if windows:
        # Avoid deploy-time dependencies on a separate VC redistributable.
        flags.append("-Ctarget-feature=+crt-static")
        cflags = ["/experimental:deterministic"]
        cflags += ["/pathmap:" + physical + "=" + logical for physical, logical in remap_flags]
        toolchain_options["CC_SHELL_ESCAPED_FLAGS"] = "1"
    else:
        cflags = ["-ffile-prefix-map=" + physical + "=" + logical for physical, logical in remap_flags]
        cflags += ["-fdebug-prefix-map=" + physical + "=" + logical for physical, logical in remap_flags]
    environment = {**os.environ, "RUSTC": rustc_path, "RUSTC_WRAPPER": "",
                   "RUSTC_WORKSPACE_WRAPPER": "", "CARGO_BUILD_RUSTC_WRAPPER": "",
                   "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER": "", "CARGO_HOME": str(cargo_home),
                   "CARGO_TARGET_DIR": str(target_dir.resolve()), "CARGO_INCREMENTAL": "0",
                   "SOURCE_DATE_EPOCH": str(epoch), "CARGO_ENCODED_RUSTFLAGS": "\x1f".join(flags),
                   "CFLAGS": shlex.join(cflags), "CXXFLAGS": shlex.join(cflags),
                   cc_key: cc_executable, **toolchain_options}
    return environment, {**toolchain_identity, "rustc": rustc.strip(), "rustcExecutable": rustc_path,
                         "rustcSelected": selected,
                         "cc": cc_version, "ccExecutable": cc_executable,
                         "ccExecutableSha256": sha256(Path(cc_executable)), "ccSelector": cc_key,
                         "pathRemapping": [{"physical": str(path), "logical": logical}
                                           for path, logical in remap]}


def encode(value: dict) -> bytes:
    return (json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True,
                       allow_nan=False) + "\n").encode("utf-8")


def system_dependencies(elf: dict) -> list[dict]:
    result = [{"backend": "runtime", "component": "GNU libc",
               "requirement": ">=" + elf["requiredGlibc"], "probe": "runtime.glibc"}]
    for name in elf["needed"]:
        versions = elf["versionRequirements"][name]
        result.append({"backend": "runtime", "component": name,
                       "requirement": "Host ELF shared object " + name + (" with symbol versions " + ", ".join(versions)
                                      if versions else " (no versioned symbol requirements)"),
                       "probe": "runtime.openssl" if name in {"libssl.so.3", "libcrypto.so.3"} else "runtime.elf"})
    for backend, component, requirement, probe in (
        ("bubblewrap", "bubblewrap", "bwrap executable and upstream-supported flags", "bubblewrap.executable"),
        ("bubblewrap", "user namespaces", "Kernel support and host policy permitting user namespaces", "bubblewrap.userns"),
        ("bubblewrap", "network namespaces", "Kernel support and host policy permitting network namespaces", "bubblewrap.netns"),
        ("bubblewrap", "seccomp", "Kernel seccomp filters permitted for the selected isolation policy", "bubblewrap.seccomp"),
        ("bubblewrap", "network helpers", "slirp4netns and relay tools when required by the selected network policy", "bubblewrap.network_helpers"),
        ("lxc", "LXC tools", "Upstream-required LXC executables discoverable", "lxc.executable"),
        ("lxc", "unprivileged LXC", "Configured subordinate IDs, user namespaces and LXC access", "lxc.unprivileged"),
        ("lxc", "privileged LXC", "Host LXC privileges and services for the selected policy", "lxc.privileged"),
    ):
        result.append({"backend": backend, "component": component, "requirement": requirement, "probe": probe})
    return result


def openssl_build_identity(messages: list[dict], target_dir: Path, target: str) -> dict:
    """Use Cargo's actual target build-script result, including cache hits."""
    root = (target_dir / target / "release/build").resolve()
    matches = [record for record in messages if record.get("reason") == "build-script-executed"
               and record.get("package_id", "").rsplit("#", 1)[-1].split("@", 1)[0] == "openssl-sys"
               and Path(record.get("out_dir", "/")).resolve().is_relative_to(root)]
    if len(matches) != 1:
        raise RuntimeError("Cargo did not identify exactly one target OpenSSL build-script result")
    record = matches[0]
    output = Path(record["out_dir"]).parent / "output"
    fields = {}
    for line in output.read_text().splitlines():
        match = re.fullmatch(r"cargo:{1,2}(version_number|include)=(.*)", line)
        if match:
            if match.group(1) in fields:
                raise RuntimeError("OpenSSL build-script metadata is duplicated")
            fields[match.group(1)] = match.group(2)
    if set(fields) != {"version_number", "include"} or not re.fullmatch(r"[0-9a-fA-F]+", fields["version_number"]):
        raise RuntimeError("OpenSSL build-script version/include provenance is incomplete")
    header = Path(fields["include"]) / "openssl/opensslv.h"
    version_text = re.findall(r'^\s*#\s*define\s+OPENSSL_VERSION_TEXT\s+"([^"]+)"', header.read_text(), re.M)
    if len(version_text) != 1:
        raise RuntimeError("The actual OpenSSL build header has no unique version text")
    return {"packageId": record["package_id"], "versionNumber": fields["version_number"],
            "versionText": version_text[0], "includeDirectory": fields["include"],
            "headerSha256": sha256(header), "buildOutputSha256": sha256(output),
            "linkedLibraries": record["linked_libs"], "linkedPaths": record["linked_paths"],
            "source": "The exact Cargo target build-script result and its selected OpenSSL header"}


def inspect_binary(library: Path, runtime_id: str, abi: dict) -> tuple[dict, dict, list]:
    if runtime_id == WINDOWS:
        binary = inspect_pe(library, abi)
        floor = binary["minimumWindows"]
        dependencies = [{"backend": "runtime", "component": "Windows",
                         "requirement": ">=" + floor, "probe": "runtime.pe"}]
        dependencies.extend({"backend": "runtime", "component": name,
                             "requirement": "Windows system library " + name, "probe": "runtime.pe"}
                            for name in binary["needed"])
        return binary, {"family": "win32", "minimumVersion": floor}, dependencies
    if runtime_id == MACOS:
        binary = inspect_macho(library, abi)
        floor = binary["minimumMacOS"]
        dependencies = [{"backend": "runtime", "component": "macOS",
                         "requirement": ">=" + floor, "probe": "runtime.dyld"}]
        dependencies.extend({"backend": "runtime", "component": name,
                             "requirement": "Apple system library " + name, "probe": "runtime.dyld"}
                            for name in binary["needed"])
        return binary, {"family": "libSystem", "minimumVersion": floor}, dependencies
    binary = inspect_elf(library, runtime_id, abi)
    return binary, {"family": "glibc", "minimumVersion": binary["requiredGlibc"]}, system_dependencies(binary)


def stage_runtime(source: Path, library: Path, runtime_id: str, output_root: Path,
                  metadata: dict | None = None) -> tuple[dict, dict, dict]:
    """Inspect a built library before writing a final, fully inventoried tree."""
    verify_source(source)
    abi, fingerprint = canonical_abi(Path(__file__).with_name("native-abi.json"))
    binary, libc, dependencies = inspect_binary(library, runtime_id, abi)
    relative = "native/" + library_name(runtime_id)
    version = effective_version()
    if metadata is None:
        metadata, _ = production_metadata(source, PINS["targets"][runtime_id])
    output_root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".runtime-", dir=output_root) as temporary:
        staging = Path(temporary)
        destination = staging / relative
        destination.parent.mkdir()
        shutil.copyfile(library, destination)
        destination.chmod(0o644)
        notices, licenses = collect_notices(source, staging, metadata["packages"])
        files = [{"path": relative, "role": "shared-library",
                  "sha256": binary["sha256"], "executable": False}, *notices]
        manifest = {"schemaVersion": 1, "sdkVersion": version, "nativeVersion": PINS["nativeVersion"],
                    "upstreamCommit": PINS["upstreamCommit"], "runtimeId": runtime_id,
                    "targetTriple": PINS["targets"][runtime_id],
                    "libc": libc,
                    "abiManifestSha256": fingerprint, "nativeFeatures": PINS["nativeFeatures"],
                    "files": files, "systemDependencies": dependencies, "licenses": licenses}
        data = encode(manifest)
        if len(data) > 65536:
            raise RuntimeError("Runtime manifest exceeds the C06 64 KiB limit")
        (staging / "runtime.json").write_bytes(data)
        for item in files:
            if sha256(staging / item["path"]) != item["sha256"]:
                raise RuntimeError("Native staging changed an inventoried file")
        final = output_root / runtime_id
        if final.exists():
            shutil.rmtree(final)
        staging.rename(final)
    return manifest, binary, metadata


def verify_runtime(directory: Path, runtime_id: str) -> dict:
    """Fail prepackaging if a final inventory disagrees with its actual binary."""
    manifest = json.loads((directory / "runtime.json").read_text())
    abi, fingerprint = canonical_abi(Path(__file__).with_name("native-abi.json"))
    if (manifest["runtimeId"], manifest["targetTriple"], manifest["nativeVersion"],
        manifest["upstreamCommit"], manifest["abiManifestSha256"], manifest["nativeFeatures"]) != (
            runtime_id, PINS["targets"][runtime_id], PINS["nativeVersion"],
            PINS["upstreamCommit"], fingerprint, PINS["nativeFeatures"]):
        raise RuntimeError("Native runtime cohort differs from the reviewed inputs")
    entries = manifest["files"]
    paths = [entry["path"] for entry in entries]
    relative = "native/" + library_name(runtime_id)
    if len(paths) != len(set(paths)) or relative not in paths:
        raise RuntimeError("Native runtime file inventory is incomplete or duplicated")
    for path in directory.rglob("*"):
        if path.is_symlink():
            raise RuntimeError("Native runtime contains an unreviewed symbolic link")
    actual = {path.relative_to(directory).as_posix() for path in directory.rglob("*") if path.is_file()}
    if actual != set(paths) | {"runtime.json"}:
        raise RuntimeError("Native runtime has unlisted or missing files")
    for entry in entries:
        path = Path(entry["path"])
        if path.is_absolute() or ".." in path.parts or "." in path.parts:
            raise RuntimeError("Native runtime contains an unsafe file path")
        if sha256(directory / path) != entry["sha256"]:
            raise RuntimeError("Native runtime file digest mismatch: " + str(path))
    binary, libc, dependencies = inspect_binary(directory / relative, runtime_id, abi)
    if manifest["libc"] != libc:
        raise RuntimeError("Runtime manifest libc floor differs from the measured binary requirement")
    if manifest["systemDependencies"] != dependencies:
        raise RuntimeError("Runtime manifest dependency versions differ from the measured binary requirements")
    return binary


def build(source: Path, runtime_id: str, target_dir: Path | None = None,
          output_root: Path | None = None) -> dict:
    source = source.resolve()
    source_identity = verify_source(source)
    if host_runtime() != runtime_id:
        raise RuntimeError("Native construction requires a matching host for " + runtime_id)
    target = PINS["targets"][runtime_id]
    target_dir = (target_dir or ROOT / "target/native-build" / runtime_id).resolve()
    output_root = (output_root or ROOT / "modules/mxc/target/native-runtime").resolve()
    epoch = source_date_epoch()
    environment, compiler_identity = compiler_environment(source, target_dir, epoch, target)
    arguments = ["cargo", "build", "--manifest-path", str(source / "src/ffi/mxc_ffi/Cargo.toml"),
                 "--locked", "--offline", "-p", "mxc_ffi", "--lib", "--release", "--target", target,
                 "--message-format=json-render-diagnostics"]
    if runtime_id == MACOS:
        # Cargo strips the shipped dylib after linking. Omit the debug map at
        # link time so physical paths cannot influence its content-derived UUID.
        arguments[1] = "rustc"
        arguments.extend(["--", "-Clink-arg=-Wl,-install_name,@rpath/libmxc_ffi.dylib,-S,-reproducible"])
    elif runtime_id == WINDOWS:
        arguments[1] = "rustc"
        arguments.extend(["--", "-Clink-arg=/Brepro", "-Clink-arg=/DEBUG:NONE", "-Clink-arg=/SUBSYSTEM:WINDOWS,10.00"])
    completed = subprocess.run(arguments, cwd=source, env=environment, encoding="utf-8", stdout=subprocess.PIPE)
    messages = [json.loads(line) for line in completed.stdout.splitlines() if line.strip()]
    for message in messages:
        if message.get("reason") == "compiler-message" and message["message"].get("rendered"):
            print(message["message"]["rendered"], file=sys.stderr, end="")
    if completed.returncode:
        raise RuntimeError("Cargo native compilation failed with exit " + str(completed.returncode))
    if verify_source(source) != source_identity:
        raise RuntimeError("Native build changed a pinned source input")
    library = target_dir / target / "release" / library_name(runtime_id)
    manifest, binary, metadata = stage_runtime(source, library, runtime_id, output_root)
    provenance = {**source_identity, "runtimeId": runtime_id, "targetTriple": target,
                  "nativeFeatures": PINS["nativeFeatures"], "buildCommand": arguments,
                  "productCommit": command(["git", "rev-parse", "HEAD"], cwd=ROOT).strip(),
                  "sourceDateEpoch": epoch, **compiler_identity,
                  "cargo": command(["cargo", "--version"]).strip(),
                  "host": {"system": platform.system(), "machine": platform.machine(),
                           "kernel": platform.release(), "libc": list(platform.libc_ver()),
                           "osRelease": Path("/etc/os-release").read_text() if Path("/etc/os-release").exists() else "unavailable"},
                  "sdkVersion": manifest["sdkVersion"],
                  "manifestSha256": sha256(output_root / runtime_id / "runtime.json"),
                  "productionPackages": len(metadata["packages"]),
                  "matchingCpuExecution": host_runtime() == runtime_id}
    if runtime_id == MACOS:
        provenance["machO"] = binary
        provenance["host"]["macOS"] = platform.mac_ver()[0]
    elif runtime_id == WINDOWS:
        provenance["pe"] = binary
        provenance["host"]["windows"] = platform.win32_ver()[1]
    else:
        provenance["elf"] = binary
        provenance["opensslBuild"] = openssl_build_identity(messages, target_dir, target)
    staged = output_root / runtime_id / "native" / library_name(runtime_id)
    if runtime_id == WINDOWS:
        # A separate process releases the loaded DLL before Windows needs to
        # remove a temporary reproduction tree.
        provenance["nativeSmoke"] = json.loads(command([sys.executable, Path(__file__).with_name("smoke.py"), staged]))
    else:
        provenance["nativeSmoke"] = smoke(staged, runtime_id == LINUX)
    evidence = ROOT / "target/native" / runtime_id
    evidence.mkdir(parents=True, exist_ok=True)
    (evidence / "provenance.json").write_bytes(encode(provenance))
    (evidence / "production-metadata.json").write_bytes(encode(metadata))
    return provenance


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source")
    parser.add_argument("--runtime-id", required=True, choices=tuple(PINS["targets"]))
    parser.add_argument("--target-dir", type=Path)
    parser.add_argument("--output-root", type=Path)
    parser.add_argument("--fetch", action="store_true")
    args = parser.parse_args()
    source = source_root(args.source)
    if args.fetch:
        fetch_source(source)
    result = build(source, args.runtime_id, args.target_dir, args.output_root)
    print(json.dumps({key: result[key] for key in
                      ("runtimeId", "sdkVersion", "manifestSha256", "matchingCpuExecution", "productionPackages")}, sort_keys=True))


if __name__ == "__main__":
    main()
