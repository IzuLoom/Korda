"""Adversarial prepackaging checks against real ELF files and controlled fixtures."""
from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import shlex
import struct
import sys
import tempfile

from build import compiler_environment, verify_runtime
from elf import inspect_elf
from reproducible import snapshot_checkout, snapshot_source
from source import PINS, command, verify_source


def rejected(operation, label: str) -> None:
    try:
        operation()
    except RuntimeError:
        return
    raise AssertionError("Prepackaging accepted " + label)


def posix_proxy(output: Path, source: Path, identity: dict) -> None:
    with tempfile.TemporaryDirectory(prefix="compiler-proxy-", dir=output) as temporary:
        directory = Path(temporary).resolve()
        dispatcher = directory / "dispatcher"
        dispatcher.write_text("#!/bin/sh\ncase \"$0\" in */rustc) exec "
                              + shlex.quote(identity["rustcExecutable"]) + " \"$@\";; *) exit 79;; esac\n")
        dispatcher.chmod(0o755)
        (directory / "rustc").symlink_to(dispatcher.name)
        previous = os.environ["PATH"]
        os.environ["PATH"] = str(directory) + os.pathsep + previous
        try:
            proxy_environment, proxy_identity = compiler_environment(source, output / "unused-target", 1)
            if proxy_environment["RUSTC"] != identity["rustcExecutable"] or proxy_identity["rustcSelected"] != str(directory / "rustc"):
                raise AssertionError("A compiler proxy was not resolved to its verified actual compiler")
        finally:
            os.environ["PATH"] = previous


def producer_rejections(output: Path, source: Path) -> None:
    print(command([sys.executable, str(Path(__file__).with_name("effective_pom.py"))]).strip())
    overrides = ["RUSTC", "CARGO_BUILD_RUSTC", "RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER",
                 "CARGO_BUILD_RUSTC_WRAPPER", "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER", "RUSTC_BOOTSTRAP",
                 "HOST_CFLAGS", "TARGET_CFLAGS", "HOST_CXXFLAGS", "TARGET_CXXFLAGS",
                 "HOST_CC", "TARGET_CC", "HOST_CXX", "TARGET_CXX",
                 "CC_x86_64-unknown-linux-gnu", "CXX_x86_64-unknown-linux-gnu"]
    if os.name == "nt":
        overrides.extend(["CL", "_LINK_", "CARGO_TARGET_X86_64_PC_WINDOWS_MSVC_LINKER", "RC_PATH"])
    for name in overrides:
        previous = os.environ.get(name)
        os.environ[name] = "unreviewed-compiler"
        try:
            rejected(lambda: compiler_environment(source, output / "unused-target", 1), name)
        finally:
            if previous is None:
                os.environ.pop(name, None)
            else:
                os.environ[name] = previous
    environment, identity = compiler_environment(source, output / "unused-target", 1)
    if environment["RUSTC"] != identity["rustcExecutable"] or any(environment[name] for name in (
            "RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER", "CARGO_BUILD_RUSTC_WRAPPER", "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER")):
        raise AssertionError("Cargo does not receive the exact checked compiler without wrappers")
    if environment[identity["ccSelector"]] != identity["ccExecutable"]:
        raise AssertionError("cc-rs does not receive the recorded target compiler")
    if os.name != "nt":
        posix_proxy(output, source, identity)
    with tempfile.TemporaryDirectory(prefix="source-rejection-", dir=output) as temporary:
        copied = Path(temporary) / "source"
        snapshot_source(source, copied)
        manifest = copied / "src/Cargo.toml"
        manifest.write_bytes(manifest.read_bytes() + b"\n# Deliberate tracked input mutation.\n")
        command(["git", "update-index", "--assume-unchanged", "src/Cargo.toml"], cwd=copied)
        rejected(lambda: verify_source(copied), "modified tracked bytes hidden from Git status")
    print(f"Native producer rejected {len(overrides)} compiler overrides and masked source mutation. Actual compiler selection passed.")


def tool_source_rejection(output: Path, source: Path) -> None:
    from sbom import build_tool
    with tempfile.TemporaryDirectory(prefix="tool-source-rejection-", dir=output) as temporary:
        copied = Path(temporary) / "source"
        snapshot_checkout(source, copied, PINS["sbom"]["sourceCommit"], "cargo-cyclonedx")
        manifest = copied / "Cargo.toml"
        manifest.write_bytes(manifest.read_bytes() + b"\n# Deliberate generator source mutation.\n")
        command(["git", "update-index", "--assume-unchanged", "Cargo.toml"], cwd=copied)
        rejected(lambda: build_tool(copied, Path(temporary) / "must-not-build"), "modified SBOM generator source hidden from Git status")
        if (Path(temporary) / "must-not-build").exists():
            raise AssertionError("Modified SBOM tool source reached compilation")
    print("Native SBOM rejected masked tracked generator mutation before compilation")


def run(output: Path, directory: Path, runtime_id: str, abi: dict) -> None:
    output.mkdir(parents=True, exist_ok=True)
    library = directory / "native/libmxc_ffi.so"
    wrong_machine = output / "wrong-machine.so"
    shutil.copyfile(library, wrong_machine)
    with wrong_machine.open("r+b") as stream:
        stream.seek(18)
        stream.write(struct.pack("<H", 183 if runtime_id == "linux-x86_64" else 62))
    rejected(lambda: inspect_elf(wrong_machine, runtime_id, abi), "a wrong CPU architecture")
    truncated = output / "truncated.so"
    truncated.write_bytes(library.read_bytes()[:32])
    rejected(lambda: inspect_elf(truncated, runtime_id, abi), "a truncated ELF header")
    exports = [entry["id"] for entry in abi["entries"]
               if entry["kind"] == "function" and entry["required_in_linux_runtime"]]
    fixture = output / "fixture.c"
    fixture.write_text("#include <stdio.h>\nvoid fixture_libc(void) { puts(\"fixture\"); }\n"
                       + "\n".join("void " + name + "(void) {}" for name in exports[1:]) + "\n")
    missing = output / "missing-export.so"
    cc = os.environ.get("CC", "cc")
    command([cc, "-shared", "-fPIC", "-Wl,-z,defs", str(fixture), "-o", str(missing)])
    rejected(lambda: inspect_elf(missing, runtime_id, abi), "a missing production export")
    rpath = output / "unexpected-rpath.so"
    command([cc, "-shared", "-fPIC", "-Wl,-rpath,/unreviewed-native-path", str(fixture), "-o", str(rpath)])
    rejected(lambda: inspect_elf(rpath, runtime_id, abi), "an unexpected native search path")
    helper = output / "unexpected.c"
    helper.write_text("void fixture_external(void) {}\n")
    command([cc, "-shared", "-fPIC", "-Wl,-soname,libfixture_unreviewed.so", str(helper),
             "-o", str(output / "libfixture_unreviewed.so")])
    fixture.write_text(fixture.read_text() + "extern void fixture_external(void);\nvoid fixture_reference(void) { fixture_external(); }\n")
    unexpected = output / "unexpected-needed.so"
    command([cc, "-shared", "-fPIC", str(fixture), "-L" + str(output),
             "-lfixture_unreviewed", "-o", str(unexpected)])
    rejected(lambda: inspect_elf(unexpected, runtime_id, abi), "an unreviewed dynamic dependency")
    changed = output / "false-libc-claim"
    shutil.copytree(directory, changed, dirs_exist_ok=True)
    manifest = json.loads((changed / "runtime.json").read_text())
    manifest["libc"]["minimumVersion"] = "2.1"
    (changed / "runtime.json").write_text(json.dumps(manifest))
    rejected(lambda: verify_runtime(changed, runtime_id), "a false older libc floor")
    manifest = json.loads((directory / "runtime.json").read_text())
    native_dependency = next(entry for entry in manifest["systemDependencies"]
                             if entry["component"] == "libcrypto.so.3")
    native_dependency["requirement"] = "Deliberately omitted required OpenSSL symbol versions"
    (changed / "runtime.json").write_text(json.dumps(manifest))
    rejected(lambda: verify_runtime(changed, runtime_id), "omitted native dependency symbol versions")
    print("Native prepackaging rejected wrong CPU, truncation, missing export, RPATH, unreviewed DSO, false libc floor and omitted version requirements")
