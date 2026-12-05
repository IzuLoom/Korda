#!/usr/bin/env python3
"""Run deterministic generator, native layout and real-MXC FFM conformance."""
from __future__ import annotations

import importlib.util
import copy
import json
import os
from pathlib import Path
import platform
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/native"))
from source import PINS, command, source_root
from build import build
from elf import inspect_elf
from layout import native_layout_probe

SPEC = importlib.util.spec_from_file_location("abi_generator", ROOT / "eng/generate/abi/generate.py")
GEN = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GEN)


def native_layout_probes(output: Path, header: Path, abi: dict, library: Path) -> None:
    structures = [entry for entry in abi["entries"] if entry["kind"] == "repr_c_struct"]
    c = ["#include <stddef.h>", "#include <stdio.h>", '#include "' + str(header) + '"', "int main(void) {"]
    expected = []
    for entry in structures:
        name, layout = entry["id"], entry["lp64_layout"]
        fields = layout["fields"]
        fmt = name + " " + " ".join(["%zu"] * (2 + len(fields))) + "\\n"
        expressions = [f"sizeof({name})", f"_Alignof({name})"] + [f"offsetof({name}, {field['name']})" for field in fields]
        c.append('    printf("' + fmt + '", ' + ", ".join(expressions) + ");")
        expected.append(name + " " + " ".join(map(str, [layout["size"], layout["alignment"]] + [field["offset"] for field in fields])))
    c.append("    return 0;\n}")
    (output / "layout.c").write_text("\n".join(c) + "\n")
    command([os.environ.get("CC", "cc"), "-std=c11", "-Wall", "-Wextra", "-Werror",
             str(output / "layout.c"), "-o", str(output / "layout-c")])
    found = command([str(output / "layout-c")]).splitlines()
    if found != expected:
        raise AssertionError("C sizes/alignments/offsets do not match reviewed LP64 ABI")
    observed = native_layout_probe(output / "rust-layout", abi, library, os.environ.get("RUSTC", "rustc"))
    if observed["observed"] != expected:
        raise AssertionError("Actual Rust layout differs from C/reviewed ABI")


def rejection_cases(header: str, preprocessed: str, abi: dict, raw: dict) -> None:
    def rejected(operation, name):
        try:
            operation()
        except (ValueError, RuntimeError):
            return
        raise AssertionError("Drift fixture was wrongly accepted: " + name)
    rejected(lambda: GEN.reconcile(header, preprocessed.replace("mxc_sandbox_kill(", "mxc_removed_kill("), abi), "missing export")
    rejected(lambda: GEN.reconcile(header.replace("int32_t mxc_spawn_json(", "int64_t mxc_spawn_json("), preprocessed, abi), "changed integer width")
    rejected(lambda: GEN.reconcile(header.replace("#define MXC_STATUS_SUCCESS 0", "#define MXC_STATUS_SUCCESS 1"), preprocessed, abi), "constant drift")
    rejected(lambda: GEN.reconcile(header, preprocessed + "\ntypedef int32_t (*MxcExtraCallback)(void *p);\n", abi), "added callback")
    changed = dict(raw)
    changed["MxcAbi.java"] = changed["MxcAbi.java"].replace("SymbolLookup.loaderLookup()", "SymbolLookup.unreviewedLookup()")
    rejected(lambda: GEN.normalize(changed, abi), "lookup normalization drift")
    changed = dict(raw)
    changed["MxcAbi$shared.java"] = changed["MxcAbi$shared.java"].replace('Boolean.getBoolean("jextract.trace.downcalls")', "Boolean.TRUE")
    rejected(lambda: GEN.normalize(changed, abi), "tracing normalization drift")
    changed = dict(raw)
    changed["MxcTelemetryConsentPresenter.java"] = changed["MxcTelemetryConsentPresenter.java"].replace("MxcAbi.C_INT", "MxcAbi.C_LONG")
    rejected(lambda: GEN.normalize(changed, abi), "callback descriptor width drift")
    for kind in GEN.ENTRY_COUNTS:
        changed = copy.deepcopy(abi)
        changed["entries"].append(copy.deepcopy(next(entry for entry in changed["entries"] if entry["kind"] == kind)))
        rejected(lambda: GEN.reconcile(header, preprocessed, changed), "duplicate " + kind + " identity")
        rejected(lambda: GEN.descriptors(changed), "duplicate descriptor input " + kind)
    changed = copy.deepcopy(abi)
    next(entry for entry in changed["entries"] if entry["kind"] == "constant")["id"] = "MxcTelemetryConsentPresenter"
    rejected(lambda: GEN.validate_inventory(changed), "cross-kind duplicate with unchanged counts")
    changed = copy.deepcopy(abi)
    changed["entries"][0]["kind"] = "unreviewed_kind"
    rejected(lambda: GEN.validate_inventory(changed), "unknown entry kind")
    changed = copy.deepcopy(abi)
    changed["counts"]["function"] += 1
    rejected(lambda: GEN.validate_inventory(changed), "incorrect declared entry count")
    changed = copy.deepcopy(abi)
    changed["entries"].pop()
    rejected(lambda: GEN.validate_inventory(changed), "missing manifest entry")
    changed = copy.deepcopy(abi)
    changed["linux_required_exports"] += 1
    rejected(lambda: GEN.validate_inventory(changed), "incorrect Linux export count")
    changed = copy.deepcopy(abi)
    next(entry for entry in changed["entries"] if entry["kind"] == "function")["required_in_linux_runtime"] = 1
    rejected(lambda: GEN.validate_inventory(changed), "non-Boolean Linux function disposition")
    for mutation in ("return", "const", "order", "extra", "nullable"):
        changed = copy.deepcopy(abi)
        callback = next(entry for entry in changed["entries"] if entry["kind"] == "callback")
        if mutation == "return":
            callback["signature"]["return_rust_type"] = "u32"
        elif mutation == "const":
            callback["signature"]["parameters"][0]["rust_type"] = "*mut c_char"
        elif mutation == "order":
            callback["signature"]["parameters"].reverse()
        elif mutation == "extra":
            callback["signature"]["parameters"].append({"name": "unreviewed", "rust_type": "i32"})
        else:
            callback["nonnull_required_by_request_consent"] = False
        rejected(lambda: GEN.reconcile(header, preprocessed, changed), "manifest callback " + mutation)
        rejected(lambda: GEN.descriptors(changed), "callback metadata " + mutation)
        rejected(lambda: GEN.normalize(raw, changed), "callback normalization " + mutation)
    print("ABI drift controls passed: generated C/Java shapes, unique manifest inventory and authoritative callback signature")


def java_probe(output: Path, generated: Path, abi: dict, library: Path) -> None:
    body = ["package " + GEN.PACKAGE + ";", "import java.lang.foreign.*;", "import java.lang.reflect.Modifier;",
            "@SuppressWarnings(\"restricted\")", "public final class AbiProbe {",
            "  private static void require(boolean condition) { if (!condition) throw new AssertionError(); }",
            "  public static void main(String[] args) {",
            "    require(AbiProbe.class.getModule().isNativeAccessEnabled());"]
    for entry in abi["entries"]:
        name = entry["id"]
        if entry["kind"] == "function" and entry["required_in_linux_runtime"]:
            body.append(f'    require(NativeGateway.handle("{name}") != null);')
            body.append(f'    require(NativeGateway.handle("{name}").type().equals(NativeGateway.descriptor("{name}").toMethodType()));')
        elif entry["kind"] == "constant":
            body.append(f'    require(NativeGateway.constant("{name}") == {entry["value"]});')
        elif entry["kind"] == "repr_c_struct":
            layout = entry["lp64_layout"]
            body += [f'    require(NativeGateway.layout("{name}").byteSize() == {layout["size"]}L);',
                     f'    require(NativeGateway.layout("{name}").byteAlignment() == {layout["alignment"]}L);',
                     f'    require(!Modifier.isPublic({name}.class.getModifiers()));']
            for field in layout["fields"]:
                body.append(f'    require(NativeGateway.offset("{name}", "{field["name"]}") == {field["offset"]}L);')
    body += ['    require(!Modifier.isPublic(MxcAbi.class.getModifiers()));',
             '    require(!Modifier.isPublic(MxcAbi$shared.class.getModifiers()));',
             '    require(!Modifier.isPublic(MxcTelemetryConsentPresenter.class.getModifiers()));',
             '    require(NativeGateway.consentDescriptor().equals(FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)));',
             '    require(NativeGateway.mxc_version().reinterpret(32).getString(0).equals("1.1.0"));',
             '    for (int iteration = 0; iteration < 256; iteration++) {',
             '      try (Arena arena = Arena.ofConfined()) {',
             '        MemorySegment request = arena.allocateFrom("{}");',
             '        MemorySegment handle = arena.allocate(ValueLayout.ADDRESS);',
             '        MemorySegment error = arena.allocate(NativeGateway.layout("MxcErrorDetail"));',
             '        try {',
             '          require(NativeGateway.mxc_spawn_json(request, 0, handle, error) == 1);',
             '          require(handle.get(ValueLayout.ADDRESS, 0).equals(MemorySegment.NULL));',
             '          require(!error.get(ValueLayout.ADDRESS, 0).equals(MemorySegment.NULL));',
             '        } finally { NativeGateway.mxc_error_detail_free(error); }',
             '        for (long offset = 0; offset < 32; offset += 8) require(error.get(ValueLayout.ADDRESS, offset).equals(MemorySegment.NULL));',
             '      }',
             '    }',
             '    System.out.println("ABI FFM: 48 handles, 5 layouts, 20 offsets, 23 constants, 256 real error/free calls passed");',
             '  }', '}']
    probe = output / "AbiProbe.java"
    probe.write_text("\n".join(body) + "\n")
    java_home = os.environ.get("JAVA_HOME")
    javac = str(Path(java_home) / "bin/javac") if java_home else "javac"
    java = str(Path(java_home) / "bin/java") if java_home else "java"
    sources = sorted(generated.rglob("*.java")) + [ROOT / "tests/abi/NativeLibrary.java", probe,
        ROOT / "modules/mxc/src/main/java" / GEN.PACKAGE.replace(".", "/") / "NativeGateway.java"]
    classes = output / "classes"
    classes.mkdir(exist_ok=True)
    source_list = output / "sources.txt"
    source_list.write_text("\n".join('"' + str(path) + '"' for path in sources) + "\n")
    command([javac, "--release", "25", "-Xlint:all", "-Werror", "-d", str(classes), "@" + str(source_list)])
    print(command([java, "--enable-native-access=ALL-UNNAMED", "-Dkorda.abi.fixture.library=" + str(library),
                   "-cp", str(classes), GEN.PACKAGE + ".AbiProbe"]), end="")


def main() -> int:
    try:
        source = source_root()
        output = ROOT / "target/abi-check"
        output.mkdir(parents=True, exist_ok=True)
        generated = output / "generated"
        native = output / "generated-native"
        first = GEN.generate(source, generated, native)
        second = GEN.generate(source, output / "regenerated", output / "regenerated-native")
        if first != second:
            raise AssertionError("Clean generation is not byte deterministic")
        abi = json.loads(GEN.ABI.read_text())
        header = (native / "mxc.h").read_text()
        preprocessed = command([os.environ.get("CC", "cc"), "-E", "-P", "-D__linux__", str(native / "mxc.h")])
        raw = {p.name: p.read_text() for p in (native / "jextract-raw" / GEN.PACKAGE.replace(".", "/")).glob("*.java")}
        rejection_cases(header, preprocessed, abi, raw)
        runtime = {"x86_64": "linux-x86_64", "aarch64": "linux-aarch64"}.get(platform.machine())
        if runtime is None or platform.system() != "Linux":
            raise RuntimeError("ABI conformance requires a matching Linux x86_64 or AArch64 CPU")
        explicit_library = os.environ.get("MXC_NATIVE_LIBRARY")
        if explicit_library:
            # An explicit local input must already be a real matching build;
            # the layout probe below also needs its adjacent Rust dependencies.
            library = Path(explicit_library).resolve()
        else:
            # Matrix jobs have independent filesystems. Build with the already
            # integrated native producer instead of assuming another job left
            # its library and Rust layout-probe dependencies in this checkout.
            target = Path(os.environ.get("MXC_NATIVE_TARGET_DIR", ROOT / "target/native-build" / runtime)).resolve()
            build(source, runtime, target, output / "native-runtime")
            library = target / PINS["targets"][runtime] / "release/libmxc_ffi.so"
        inspect_elf(library, runtime, abi)
        native_layout_probes(output, native / "mxc.h", abi, library)
        java_probe(output, generated, abi, library)
        print("ABI conformance passed on " + runtime + "; other CPU execution is a separate gate")
        return 0
    except (AssertionError, OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        print("ABI conformance failed: " + str(error), file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stderr:
            print(error.stderr, file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
