#!/usr/bin/env python3
"""Run deterministic generator, native layout and real-MXC FFM conformance."""
from __future__ import annotations

import copy
from contextlib import redirect_stderr
import importlib.util
from io import StringIO
import json
import os
from pathlib import Path
import subprocess
import sys
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/native"))
from source import PINS, command, source_root
from build import build, host_runtime
from macho import inspect_macho
from pe import inspect_pe
from runtimes import MACOS, WINDOWS, library_name
from elf import inspect_elf
from layout import native_layout_probe
from metadata import validate_metadata, generated_options
sys.path.insert(0, str(ROOT))
from eng.build.commands import java_tool, native_executable

SPEC = importlib.util.spec_from_file_location("abi_generator", ROOT / "eng/generate/abi/generate.py")
GEN = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GEN)


def windows_extractor_recovery(output: Path) -> None:
    crash = ("Command failed (5)\nlibclang: crash detected during reparsing\n"
             "fatal: Unexpected exception java.lang.IllegalStateException: Re-parsing failed: Crashed occurred\n")
    ordinary = "Command failed (5)\nlibclang: crash detected during reparsing\nerror: invalid declaration\n"
    for name, failures, expected_error in (
        ("recover", [crash], None),
        ("repeated", [crash, crash], crash),
        ("unrelated", [ordinary], ordinary),
    ):
        work = output / name
        work.mkdir(parents=True, exist_ok=True)
        raw = work / "jextract-raw"
        raw.mkdir(exist_ok=True)
        original = raw / "previous"
        original.write_text("previous")
        calls = []

        def extract(args, *, env):
            temporary = Path(env["TEMP"])
            staged = Path(args[args.index("--output") + 1])
            if not (str(temporary) == env["TMP"] == env["TMPDIR"]
                    and args[1] == "-Djava.io.tmpdir=" + str(temporary)
                    and staged.parent == temporary and temporary.parent == work):
                raise AssertionError("Extractor did not receive its own writable directory")
            calls.append(temporary)
            staged.mkdir()
            if len(calls) <= len(failures):
                (staged / "incomplete").write_text("incomplete")
                raise RuntimeError(failures[len(calls) - 1])
            (staged / "completed").write_text("completed")

        messages = StringIO()
        with patch.object(GEN, "command", side_effect=extract), redirect_stderr(messages):
            try:
                GEN.extract_java(["java", "-m", "jextract"], [], work / "mxc.h", raw, WINDOWS)
            except RuntimeError as failure:
                if str(failure) != expected_error or not original.is_file():
                    raise
            else:
                if expected_error is not None or not (raw / "completed").is_file() or original.exists():
                    raise AssertionError("Extractor published the wrong output")
        if len(calls) != 1 + (name != "unrelated") or len(set(calls)) != len(calls) or any(path.exists() for path in calls):
            raise AssertionError("Extractor retry count or temporary directory lifetime is incorrect")
        if messages.getvalue().count("Retrying jextract once") != (name != "unrelated"):
            raise AssertionError("Extractor did not report the expected retry diagnostic")


def native_layout_probes(output: Path, header: Path, abi: dict, library: Path, *, windows: bool) -> None:
    structures = [entry for entry in abi["entries"] if entry["kind"] == "repr_c_struct"]
    c = ["#include <stddef.h>", "#include <stdio.h>", '#include "' + header.as_posix() + '"',
         '_Static_assert(sizeof(void *) == 8, "64-bit pointer required");',
         '_Static_assert(sizeof(size_t) == 8 && sizeof(ptrdiff_t) == 8, "64-bit pointer-sized layout required");']
    if windows:
        c.append('_Static_assert(sizeof(long) == 4, "Windows x64 uses the LLP64 data model");')
    c.append("int main(void) {")
    expected = []
    for entry in structures:
        name, layout = entry["id"], entry["lp64_layout"]
        fields = layout["fields"]
        fmt = name + " " + " ".join(["%zu"] * (2 + len(fields))) + "\\n"
        expressions = [f"sizeof({name})", f"_Alignof({name})"] + [f"offsetof({name}, {field['name']})" for field in fields]
        c.append('    printf("' + fmt + '", ' + ", ".join(expressions) + ");")
        expected.append(name + " " + " ".join(map(str, [layout["size"], layout["alignment"]] + [field["offset"] for field in fields])))
    c.append("    return 0;\n}")
    source = output / "layout.c"
    source.write_text("\n".join(c) + "\n")
    executable = native_executable(output / "layout-c")
    compiler, msvc = GEN.compiler()
    args = (["/nologo", "/std:c11", "/W4", "/WX", str(source), "/Fe:" + str(executable)]
            if msvc else ["-std=c11", "-Wall", "-Wextra", "-Werror", str(source), "-o", str(executable)])
    command([compiler, *args], cwd=output)
    found = command([str(executable)]).splitlines()
    if found != expected:
        raise AssertionError("C sizes/alignments/offsets do not match the reviewed 64-bit ABI")
    observed = native_layout_probe(output / "rust-layout", abi, library, os.environ.get("RUSTC", "rustc"))
    if observed["observed"] != expected:
        raise AssertionError("Actual Rust layout differs from C/reviewed ABI")


def rejection_cases(header: str, preprocessed: str, abi: dict, raw: dict, *, windows: bool) -> None:
    def reconcile(raw_header, selected, manifest):
        GEN.reconcile(raw_header, selected, manifest, windows=windows)

    def rejected(operation, name):
        try:
            operation()
        except (ValueError, RuntimeError):
            return
        raise AssertionError("Drift fixture was wrongly accepted: " + name)
    rejected(lambda: reconcile(header, preprocessed.replace("mxc_sandbox_kill(", "mxc_removed_kill("), abi), "missing export")
    rejected(lambda: reconcile(header.replace("int32_t mxc_spawn_json(", "int64_t mxc_spawn_json("), preprocessed, abi), "changed integer width")
    rejected(lambda: reconcile(header.replace("#define MXC_STATUS_SUCCESS 0", "#define MXC_STATUS_SUCCESS 1"), preprocessed, abi), "constant drift")
    rejected(lambda: reconcile(header, preprocessed + "\ntypedef int32_t (*MxcExtraCallback)(void *p);\n", abi), "added callback")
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
        rejected(lambda: reconcile(header, preprocessed, changed), "duplicate " + kind + " identity")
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
        rejected(lambda: reconcile(header, preprocessed, changed), "manifest callback " + mutation)
        rejected(lambda: GEN.descriptors(changed), "callback metadata " + mutation)
        rejected(lambda: GEN.normalize(raw, changed), "callback normalization " + mutation)
    print("ABI drift controls passed: generated C/Java shapes, unique manifest inventory and authoritative callback signature")


def metadata_rejections(inventory: dict, abi: dict, source: str) -> None:
    def rejected(changed, name):
        try:
            validate_metadata(changed, abi)
        except ValueError as failure:
            if name.startswith("union") and not str(failure).startswith("Foreign registrations"):
                raise AssertionError("Union-only mutation failed an unrelated metadata check") from failure
            return
        raise AssertionError("AOT metadata drift was wrongly accepted: " + name)
    for name in ("return", "arity", "mxc-options", "posix-capture", "posix-variadic", "windows-capture",
                 "posix-capture-type", "posix-variadic-type", "darwin-poll-width", "union-capture-type",
                 "union-variadic-type", "union", "callback"):
        # Match the emitted JSON: the generator's in-memory dictionaries can
        # alias function/POSIX entries to the deduplicated registration union.
        changed = json.loads(json.dumps(inventory))
        if name == "return":
            changed["functions"]["mxc_run_json"]["returnType"] = "long"
        elif name == "arity":
            changed["functions"]["mxc_run_json"]["parameterTypes"].append("int")
        elif name == "mxc-options":
            changed["functions"]["mxc_run_json"]["options"] = {"captureCallState": True}
        elif name == "posix-capture":
            changed["posix"]["read"].pop("options")
        elif name == "windows-capture":
            changed["windows"]["ReadFile"].pop("options")
        elif name == "posix-variadic":
            changed["posix"]["fcntl"]["options"].pop("firstVariadicArg")
        elif name == "posix-capture-type":
            changed["posix"]["read"]["options"]["captureCallState"] = 1
        elif name == "posix-variadic-type":
            changed["posix"]["fcntl"]["options"]["firstVariadicArg"] = 2.0
        elif name == "darwin-poll-width":
            changed["posix"]["poll_darwin"]["parameterTypes"][1] = "long"
        elif name == "union-capture-type":
            next(row for row in changed["foreign"]["downcalls"]
                 if row.get("options", {}).get("captureCallState") is True)["options"]["captureCallState"] = 1
        elif name == "union-variadic-type":
            next(row for row in changed["foreign"]["downcalls"]
                 if "firstVariadicArg" in row.get("options", {}))["options"]["firstVariadicArg"] = 2.0
        elif name == "union":
            changed["foreign"]["downcalls"].pop()
        else:
            changed["consentCallback"]["returnType"] = "long"
        rejected(changed, name)
    changed = source.replace("downcallHandle(ADDR, DESC)",
                             "downcallHandle(ADDR, DESC, Linker.Option.critical(false))", 1)
    if changed == source:
        raise AssertionError("Generated-option mutation did not change its target")
    try:
        generated_options(changed)
    except ValueError:
        pass
    else:
        raise AssertionError("A changed generated linker option was wrongly accepted")
    print("AOT metadata controls: MXC, POSIX, Windows and callback signatures passed")


def java_probe(output: Path, generated: Path, abi: dict, library: Path, inventory: dict, *, windows: bool) -> None:
    body = ["package " + GEN.PACKAGE + ";", "import java.lang.foreign.*;", "import java.lang.reflect.Modifier;",
            "@SuppressWarnings(\"restricted\")", "public final class AbiProbe {",
            "  private static void require(boolean condition) { if (!condition) throw new AssertionError(); }",
            "  private static MemoryLayout plain(MemoryLayout value) {",
            "    return (value instanceof AddressLayout address ? address.withoutTargetLayout() : value).withoutName();",
            "  }",
            "  private static FunctionDescriptor plain(FunctionDescriptor value) {",
            "    MemoryLayout[] parameters = value.argumentLayouts().stream().map(AbiProbe::plain).toArray(MemoryLayout[]::new);",
            "    return value.returnLayout().map(result -> FunctionDescriptor.of(plain(result), parameters)).orElseGet(() -> FunctionDescriptor.ofVoid(parameters));",
            "  }",
            "  private static FunctionDescriptor metadata(String result, String... parameters) {",
            "    var layouts = Linker.nativeLinker().canonicalLayouts();",
            "    MemoryLayout[] arguments = java.util.Arrays.stream(parameters).map(name -> plain(layouts.get(name))).toArray(MemoryLayout[]::new);",
            '    return result.equals("void") ? FunctionDescriptor.ofVoid(arguments) : FunctionDescriptor.of(plain(layouts.get(result)), arguments);',
            "  }",
            "  private static void checkMetadata(String name, FunctionDescriptor expected) throws ReflectiveOperationException {",
            '    if (!plain(NativeGateway.descriptor(name)).equals(expected)) throw new AssertionError("ABI metadata mismatch: " + name);',
            "    require(NativeGateway.handle(name).type().equals(expected.toMethodType()));",
            "    var wrapper = NativeGateway.class.getMethod(name, expected.toMethodType().parameterArray());",
            "    require(wrapper.getReturnType().equals(expected.toMethodType().returnType()) && Modifier.isStatic(wrapper.getModifiers()));",
            "  }",
            "  public static void main(String[] args) throws ReflectiveOperationException {",
            "    require(AbiProbe.class.getModule().isNativeAccessEnabled());"]
    functions = GEN.runtime_functions(abi, windows=windows)
    for entry in abi["entries"]:
        name = entry["id"]
        if name in functions:
            body.append(f'    require(NativeGateway.handle("{name}") != null);')
            body.append(f'    require(NativeGateway.handle("{name}").type().equals(NativeGateway.descriptor("{name}").toMethodType()));')
            row = inventory["functions"][name]
            arguments = ", ".join(json.dumps(value) for value in [row["returnType"], *row["parameterTypes"]])
            body.append(f'    checkMetadata("{name}", metadata({arguments}));')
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
             '    require(plain(NativeGateway.consentDescriptor()).equals(metadata("int", "void*", "void*")));',
             '    for (FunctionDescriptor wrong : new FunctionDescriptor[] {metadata("long long", "void*", "int", "void*"), metadata("int", "void*", "int")}) {',
             '      boolean refused = false;',
             '      try { checkMetadata("mxc_run_json", wrong); } catch (AssertionError failure) {',
             '        if (!failure.getMessage().startsWith("ABI metadata mismatch: ")) throw failure;',
             '        refused = true;',
             '      }',
             '      require(refused);',
             '    }',
             f'    System.out.println("ABI metadata: all {len(functions)} actual descriptors/handles/gateway carriers match");',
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
             f'    System.out.println("ABI FFM: {len(functions)} handles, 5 layouts, 20 offsets, 23 constants, 256 real error/free calls passed");']
    if windows:
        body += ['    try (Arena arena = Arena.ofConfined()) {',
                 '      MemorySegment output = arena.allocate(ValueLayout.ADDRESS);',
                 '      MemorySegment error = arena.allocate(NativeGateway.layout("MxcErrorDetail"));',
                 '      MemorySegment invalid = arena.allocateFrom("{");',
                 '      require(NativeGateway.mxc_probe_request_json(invalid).equals(MemorySegment.NULL));',
                 '      try {',
                 '        require(NativeGateway.mxc_probe_request_json_with_error(invalid, output, error) == 1);',
                 '        require(output.get(ValueLayout.ADDRESS, 0).equals(MemorySegment.NULL));',
                 '        require(!error.get(ValueLayout.ADDRESS, 0).equals(MemorySegment.NULL));',
                 '      } finally { NativeGateway.mxc_error_detail_free(error); }',
                 '      for (long offset = 0; offset < 32; offset += 8) require(error.get(ValueLayout.ADDRESS, offset).equals(MemorySegment.NULL));',
                 '    }',
                 '    System.out.println("Windows request probes: invalid request, owned structured error and null result passed");']
    body += ['  }', '}']
    probe = output / "AbiProbe.java"
    probe.write_text("\n".join(body) + "\n")
    sources = sorted(generated.rglob("*.java")) + [ROOT / "tests/abi/NativeLibrary.java", probe,
        ROOT / "modules/mxc/src/main/java" / GEN.PACKAGE.replace(".", "/") / "NativeGateway.java"]
    classes = output / "classes"
    classes.mkdir(exist_ok=True)
    source_list = output / "sources.txt"
    source_list.write_text("\n".join('"' + path.as_posix() + '"' for path in sources) + "\n", encoding="utf-8")
    command([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "-d", str(classes), "@" + str(source_list)])
    print(command([java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-Dkorda.abi.fixture.library=" + str(library),
                   "-cp", str(classes), GEN.PACKAGE + ".AbiProbe"]), end="")


def main() -> int:
    try:
        source = source_root()
        runtime = host_runtime()
        if runtime is None:
            raise RuntimeError("ABI conformance requires a matching supported native host")
        windows = runtime == WINDOWS
        output = ROOT / "target/abi-check"
        output.mkdir(parents=True, exist_ok=True)
        if windows:
            windows_extractor_recovery(output / "extractor-recovery")
        generated = output / "generated"
        native = output / "generated-native"
        first = GEN.generate(source, generated, native)
        second = GEN.generate(source, output / "regenerated", output / "regenerated-native")
        if first != second:
            raise AssertionError("Clean generation is not byte deterministic")
        abi = json.loads(GEN.ABI.read_text())
        header = (native / "mxc.h").read_text(encoding="utf-8")
        preprocessed = GEN.preprocess(native / "mxc.h", windows=windows)
        raw = {p.name: p.read_text(encoding="utf-8")
               for p in (native / "jextract-raw" / GEN.PACKAGE.replace(".", "/")).glob("*.java")}
        rejection_cases(header, preprocessed, abi, raw, windows=windows)
        validate_metadata(first, abi)
        generated_source = (generated / GEN.PACKAGE.replace(".", "/") / "MxcAbi.java").read_text(encoding="utf-8")
        generated_options(generated_source)
        metadata_rejections(first, abi, generated_source)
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
            library = target / PINS["targets"][runtime] / "release" / library_name(runtime)
        if runtime == MACOS:
            inspect_macho(library, abi)
        elif windows:
            inspect_pe(library, abi)
        else:
            inspect_elf(library, runtime, abi)
        native_layout_probes(output, native / "mxc.h", abi, library, windows=windows)
        java_probe(output, generated, abi, library, first, windows=windows)
        print("ABI conformance passed on " + runtime + "; other CPU execution is a separate gate")
        return 0
    except (AssertionError, OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        print("ABI conformance failed: " + str(error), file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stderr:
            print(error.stderr, file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
