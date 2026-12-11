#!/usr/bin/env python3
"""Generate private FFM declarations from the pinned Rust C ABI."""
from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "eng/native"))
from source import canonical_abi, command, source_root, verify_source
from runtimes import MACOS, WINDOWS, WINDOWS_ONLY_EXPORTS, host_runtime

HERE = Path(__file__).resolve().parent
PACKAGE = "io.github.izuloom.korda.mxc.internal.ffi.generated"
TOOLS = json.loads((HERE / "tools.json").read_text())
ABI = ROOT / "eng/native/native-abi.json"
ENTRY_COUNTS = {"function": 55, "constant": 23, "repr_c_struct": 5, "opaque_handle": 4, "callback": 1}


def runtime_functions(abi: dict, *, windows: bool = False) -> dict:
    return {entry["id"]: entry for entry in abi["entries"] if entry["kind"] == "function"
            and (entry["required_in_linux_runtime"] or (windows and entry["id"] in WINDOWS_ONLY_EXPORTS))}


def compiler() -> tuple[str, bool]:
    executable = os.environ.get("CC", "cl" if os.name == "nt" else "cc")
    return executable, Path(executable).stem.lower() in {"cl", "clang-cl"}


def preprocess(header: Path, *, windows: bool = False) -> str:
    executable, msvc = compiler()
    flags = ["/nologo", "/EP", "/TC"] if msvc else ["-E", "-P", "-x", "c"]
    if windows:
        flags.append("/DMXC_WINDOWS=1" if msvc else "-DMXC_WINDOWS=1")
    return command([executable, *flags, str(header)])


def validate_inventory(abi: dict) -> dict:
    """Reject ambiguous inventory rows before constructing any name lookup."""
    if abi.get("schema_version") != 1 or abi.get("document_type") != "native_abi_manifest":
        raise ValueError("Unknown native ABI manifest format")
    entries = abi.get("entries")
    if not isinstance(entries, list) or any(not isinstance(entry, dict) for entry in entries):
        raise ValueError("Native ABI entries must be an explicit list of objects")
    names = [entry.get("id") for entry in entries]
    if any(not isinstance(name, str) or not re.fullmatch(r"[A-Za-z_]\w*", name) for name in names):
        raise ValueError("Native ABI entry has an invalid identity")
    if len(names) != len(set(names)):
        raise ValueError("Native ABI entry identities must be unique across all kinds")
    kinds = [entry.get("kind") for entry in entries]
    if any(not isinstance(kind, str) or kind not in ENTRY_COUNTS for kind in kinds):
        raise ValueError("Unknown native ABI entry kind")
    if Counter(kinds) != ENTRY_COUNTS or abi.get("counts") != ENTRY_COUNTS:
        raise ValueError("Native ABI inventory counts differ from the reviewed baseline")
    functions = [entry for entry in entries if entry["kind"] == "function"]
    if any(type(entry.get("required_in_linux_runtime")) is not bool for entry in functions):
        raise ValueError("Each function needs an explicit Boolean Linux disposition")
    linux = [entry for entry in functions if entry["required_in_linux_runtime"]]
    excluded = [entry for entry in functions if not entry["required_in_linux_runtime"]]
    if len(linux) != 48 or abi.get("linux_required_exports") != 48:
        raise ValueError("Native ABI Linux export count drifted")
    if Counter((entry.get("linux"), entry.get("disposition")) for entry in excluded) != {
            ("absent", "excluded_platform"): 2,
            ("test_feature_only", "test_support_only_excluded_from_runtime"): 5}:
        raise ValueError("Native ABI platform/test-only function dispositions drifted")
    callback = next(entry for entry in entries if entry["kind"] == "callback")
    if (callback["id"] != "MxcTelemetryConsentPresenter"
            or callback.get("linux") != "declared_not_invoked"
            or callback.get("disposition") != "require_valid_internal_callback_when_native_action_called"
            or callback.get("nonnull_required_by_request_consent") is not True):
        raise ValueError("Native ABI callback identity or Linux disposition drifted")
    signature = callback.get("signature")
    if signature != {"return_rust_type": "i32", "parameters": [
            {"name": "prompt_json_utf8", "rust_type": "*const c_char"},
            {"name": "context", "rust_type": "*mut c_void"}]}:
        raise ValueError("Manifest consent signature differs from the reviewed C02/C05 contract")
    return callback


def c_type(rust: str) -> str:
    rust = rust.removeprefix("crate::")
    if rust.startswith("*const "):
        return "const " + c_type(rust[7:]) + "*"
    if rust.startswith("*mut "):
        return c_type(rust[5:]) + "*"
    if rust in {"c_char", "c_void", "i32", "u32", "u16", "u8", "usize", "isize", "void"}:
        return {"c_char": "char", "c_void": "void", "i32": "int32_t", "u32": "uint32_t",
                "u16": "uint16_t", "u8": "uint8_t", "usize": "size_t", "isize": "ptrdiff_t",
                "void": "void"}[rust]
    if rust.startswith("Mxc"):
        return rust
    raise ValueError("Unknown Rust ABI type: " + rust)


def type_key(value: str) -> str:
    return re.sub(r"\s+", "", value.replace("struct ", ""))


def without_comments(text: str) -> str:
    return re.sub(r"/\*.*?\*/|//[^\n]*", "", text, flags=re.S)


def declarations(header: str) -> dict[str, tuple[str, list[str]]]:
    clean = without_comments(header)
    matches = re.findall(r"^([A-Za-z_][A-Za-z0-9_ *]*?)\b(mxc_\w+)\s*\(([^;{}]*)\)\s*;",
                         clean, flags=re.M)
    result = {}
    for returned, name, parameters in matches:
        values = [] if parameters.strip() in {"", "void"} else parameters.split(",")
        types = []
        for value in values:
            match = re.fullmatch(r"(.+?)[ \t\n]+([A-Za-z_]\w*)", value.strip())
            if not match:
                match = re.fullmatch(r"(.+\*)([A-Za-z_]\w*)", value.strip())
            if not match:
                raise ValueError("Unrecognized C parameter: " + value)
            types.append(type_key(match.group(1)))
        if name in result:
            raise ValueError("Duplicate C function: " + name)
        result[name] = (type_key(returned), types)
    return result


def reconcile(header: str, preprocessed: str, abi: dict, *, windows: bool = False) -> None:
    callback = validate_inventory(abi)
    all_functions = {e["id"]: e for e in abi["entries"] if e["kind"] == "function"}
    runtime = runtime_functions(abi, windows=windows)
    for text, expected in ((header, all_functions), (preprocessed, runtime)):
        actual = declarations(text)
        if set(actual) != set(expected):
            raise ValueError(f"C export drift: missing={sorted(set(expected)-set(actual))}, extra={sorted(set(actual)-set(expected))}")
        for name, entry in expected.items():
            signature = (type_key(c_type(entry["return_rust_type"])),
                         [type_key(c_type(p["rust_type"])) for p in entry["parameters"]])
            if actual[name] != signature:
                raise ValueError(f"C signature drift for {name}: {actual[name]} != {signature}")
    clean = without_comments(header)
    constants = dict(re.findall(r"^#define\s+(MXC_\w+)\s+(-?\d+)\s*$", clean, flags=re.M))
    expected_constants = {e["id"]: str(e["value"]) for e in abi["entries"] if e["kind"] == "constant"}
    if constants != expected_constants:
        raise ValueError("C constant names/values differ from the reviewed ABI")
    concrete = dict(re.findall(r"typedef\s+struct\s+(Mxc\w+)\s*\{([^}]+)\}\s*\1\s*;", clean, flags=re.S))
    expected_structs = {e["id"]: e for e in abi["entries"] if e["kind"] == "repr_c_struct"}
    if set(concrete) != set(expected_structs):
        raise ValueError("Concrete C structure set drifted")
    for name, entry in expected_structs.items():
        fields = []
        for raw in concrete[name].split(";"):
            if not raw.strip():
                continue
            found = re.fullmatch(r"(.+?)([A-Za-z_]\w*)", raw.strip(), flags=re.S)
            if not found:
                raise ValueError("Unknown C field shape: " + raw)
            fields.append((found.group(2), type_key(found.group(1))))
        expected = [(f["name"], type_key(c_type(f["rust_type"]))) for f in entry["lp64_layout"]["fields"]]
        if fields != expected:
            raise ValueError("C structure field/order/width drift: " + name)
    runtime_clean = without_comments(preprocessed)
    opaque = set(re.findall(r"typedef\s+struct\s+(Mxc\w+)\s+\1\s*;", runtime_clean))
    if opaque != {e["id"] for e in abi["entries"] if e["kind"] == "opaque_handle"}:
        raise ValueError("Runtime opaque handle declarations drifted")
    callbacks = re.findall(r"typedef\s+(\w+)\s*\(\*(Mxc\w+)\)\s*\(([^;]*)\)\s*;", runtime_clean)
    if len(callbacks) != 1 or callbacks[0][1] != callback["id"]:
        raise ValueError("Unknown or missing callback declaration")
    callback_types = [type_key(re.sub(r"[A-Za-z_]\w*\s*$", "", v)) for v in callbacks[0][2].split(",")]
    signature = callback["signature"]
    if (type_key(callbacks[0][0]), callback_types) != (
            type_key(c_type(signature["return_rust_type"])),
            [type_key(c_type(parameter["rust_type"])) for parameter in signature["parameters"]]):
        raise ValueError("Consent callback signature drifted")


def normalize(sources: dict[str, str], abi: dict) -> dict[str, str]:
    signature = validate_inventory(abi)["signature"]
    if len(sources) != TOOLS["jextract"]["outputClassCount"]:
        raise ValueError("Unexpected jextract top-level class count")
    output = dict(sources)
    header = output["MxcAbi.java"]
    arena = "    static final Arena LIBRARY_ARENA = Arena.ofAuto();\n\n"
    lookup = ("    static final SymbolLookup SYMBOL_LOOKUP = SymbolLookup.loaderLookup()\n"
              "            .or(Linker.nativeLinker().defaultLookup());")
    if header.count(arena) != 1 or header.count(lookup) != 1:
        raise ValueError("jextract library arena/lookup shape drifted")
    callback = output["MxcTelemetryConsentPresenter.java"]
    declarations = re.findall(r"private static final FunctionDescriptor \$DESC = (FunctionDescriptor\.of\([\s\S]*?\));", callback)
    carriers = {"i32": "MxcAbi.C_INT", "*const c_char": "MxcAbi.C_POINTER", "*mut c_void": "MxcAbi.C_POINTER"}
    expected = "FunctionDescriptor.of(" + ",".join(carriers[value] for value in [
        signature["return_rust_type"], *[parameter["rust_type"] for parameter in signature["parameters"]]]) + ")"
    if len(declarations) != 1 or re.sub(r"\s+", "", declarations[0]) != expected:
        raise ValueError("jextract consent descriptor shape drifted")
    # Copy the authoritative generated descriptor without initializing the
    # optional reflective callback factory. Static Native Image upcalls use
    # unbounded address carriers; no reflection registration is needed.
    descriptor = declarations[0].replace("MxcAbi.C_POINTER", "MxcAbi.C_POINTER.withoutTargetLayout()")
    header = header.replace(arena, "    static final FunctionDescriptor CONSENT_DESCRIPTOR = " + descriptor + ";\n\n").replace(lookup,
        "    static final SymbolLookup SYMBOL_LOOKUP = "
        "io.github.izuloom.korda.mxc.internal.loading.NativeLibrary.lookup();")
    output["MxcAbi.java"] = header
    shared = output["MxcAbi$shared.java"]
    tracing = '    static final boolean TRACE_DOWNCALLS = Boolean.getBoolean("jextract.trace.downcalls");'
    if shared.count(tracing) != 1:
        raise ValueError("jextract tracing shape drifted")
    # MXC declares fixed-width integers and pointer-sized values. On these
    # targets a 64-bit carrier is always represented by C long long. jextract
    # may spell the same layout C long on LP64. Avoid initializing an LP64
    # cast on Windows or an LLP64 cast on POSIX, including with the all JAR.
    c_long = re.compile(
        r'^    public static final ValueLayout\.Of(Long|Int) C_LONG = \(ValueLayout\.Of\1\) '
        r'Linker\.nativeLinker\(\)\.canonicalLayouts\(\)\.get\("long"\);\n', re.M)
    c_long_match = c_long.search(shared)
    if not c_long_match:
        raise ValueError("jextract C long layout declaration drifted")
    portable_long = "C_INT" if c_long_match.group(1) == "Int" else "C_LONG_LONG"
    shared = c_long.sub("", shared)
    shared = re.sub(r"^    public static final ValueLayout\.OfDouble C_LONG_DOUBLE = [^;]+;\n",
                    "", shared, flags=re.M)
    output["MxcAbi$shared.java"] = shared.replace(tracing, "    static final boolean TRACE_DOWNCALLS = false;")
    for name, source in output.items():
        source = re.sub(r"\bC_LONG\b", portable_long, source)
        if re.search(r"\bC_LONG_DOUBLE\b", source):
            raise ValueError("Unreviewed long double ABI declaration: " + name)
        private, count = re.subn(r"^public ((?:final )?class \S+)",
                                '@SuppressWarnings("restricted")\n\\1', source, flags=re.M)
        if count != 1:
            raise ValueError("jextract top-level visibility shape drifted: " + name)
        output[name] = private
    return output


def jextract_command(installation: Path) -> list[str]:
    """Select the pinned extractor for the actual build host."""
    runtime = host_runtime()
    if runtime in {MACOS, "linux-x86_64"}:
        return [str(installation / "bin/jextract")]
    if runtime == WINDOWS:
        return [str(installation / "runtime/bin/java.exe"), "-m",
                "org.openjdk.jextract/org.openjdk.jextract.JextractTool"]
    raise RuntimeError("Unsupported jextract build host: " + platform.system() + " " + platform.machine())


def foreign_type(rust: str) -> str:
    if rust.startswith("*") or rust == "MxcTelemetryConsentPresenter":
        return "void*"
    values = {"void": "void", "i32": "int", "u32": "int", "u16": "short",
              "usize": "size_t", "isize": "long long"}
    if rust not in values:
        raise ValueError("Unreviewed foreign metadata type: " + rust)
    return values[rust]


def descriptors(abi: dict) -> dict:
    callback = validate_inventory(abi)["signature"]
    functions = {}
    unique = {}
    for entry in runtime_functions(abi, windows=True).values():
        descriptor = {"returnType": foreign_type(entry["return_rust_type"]),
                      "parameterTypes": [foreign_type(p["rust_type"]) for p in entry["parameters"]]}
        functions[entry["id"]] = descriptor
        unique[json.dumps(descriptor, sort_keys=True)] = descriptor
    if len(functions) != 50 or len(unique) != 15:
        raise ValueError("Reviewed 50-function/15-descriptor native baseline drifted")
    posix = json.loads((HERE / "posix-signatures.json").read_text())
    windows = json.loads((HERE / "windows-signatures.json").read_text())
    for descriptor in [*posix.values(), *windows.values()]:
        unique[json.dumps(descriptor, sort_keys=True)] = descriptor
    return {"functions": functions, "posix": posix, "windows": windows,
            "consentCallback": {"returnType": foreign_type(callback["return_rust_type"]),
                                "parameterTypes": [foreign_type(parameter["rust_type"]) for parameter in callback["parameters"]]},
            "foreign": {"downcalls": [unique[key] for key in sorted(unique)]}}


def extract_java(extractor: list[str], options: list[str], header: Path, raw: Path, runtime: str) -> None:
    if runtime != WINDOWS:
        if raw.exists():
            shutil.rmtree(raw)
        command([*extractor, "--output", str(raw), *options, str(header)])
        return

    # jextract creates a temporary precompiled header while libclang reparses
    # macros. After a Windows reparse crash, start one fresh process with its
    # own temporary state and publish only a completed extraction.
    crash = {"libclang: crash detected during reparsing",
             "fatal: Unexpected exception java.lang.IllegalStateException: Re-parsing failed: Crashed occurred"}
    for attempt in range(2):
        with tempfile.TemporaryDirectory(prefix=".jextract-", dir=raw.parent) as temporary:
            staged = Path(temporary) / "raw"
            environment = dict(os.environ, TEMP=temporary, TMP=temporary, TMPDIR=temporary)
            launcher = [extractor[0], "-Djava.io.tmpdir=" + temporary, *extractor[1:]]
            try:
                command([*launcher, "--output", str(staged), *options, str(header)], env=environment)
            except RuntimeError as error:
                if attempt or not crash.issubset(str(error).splitlines()):
                    raise
                print("Windows libclang macro reparse crashed. Retrying jextract once in a fresh process.", file=sys.stderr)
                continue
            if raw.exists():
                shutil.rmtree(raw)
            staged.replace(raw)
            return


def generate(source: Path, output: Path, native_output: Path) -> dict:
    provenance = verify_source(source)
    abi, fingerprint = canonical_abi(ABI)
    validate_inventory(abi)
    cbindgen = os.environ.get("CBINDGEN", "cbindgen")
    jextract = os.environ.get("JEXTRACT", "jextract")
    if command([cbindgen, "--version"]).strip() != "cbindgen " + TOOLS["cbindgen"]:
        raise RuntimeError("cbindgen version does not match its fixed pin")
    runtime = host_runtime()
    extractor_pin = TOOLS["jextract"].get(runtime, TOOLS["jextract"])
    archive = os.environ.get("JEXTRACT_ARCHIVE")
    if not archive or hashlib.sha256(Path(archive).read_bytes()).hexdigest() != extractor_pin["sha256"]:
        raise RuntimeError("Set JEXTRACT_ARCHIVE to the SHA-256 verified official pinned distribution")
    # Bind the invoked installation to the archive, not only its version text.
    import tarfile
    installation = Path(jextract).resolve().parent.parent
    with tarfile.open(archive) as bundle:
        for member in bundle.getmembers():
            if not member.isfile():
                continue
            relative = Path(*Path(member.name).parts[1:])
            expected = bundle.extractfile(member).read()
            if (installation / relative).read_bytes() != expected:
                raise RuntimeError("jextract installation bytes differ from pinned archive: " + str(relative))
    extractor = jextract_command(installation)
    reported = subprocess.run([*extractor, "--version"], check=True, text=True,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT).stdout
    if reported.splitlines() != ["jextract 25", "JDK version 25+37-3491", "LibClang version clang version 13.0.0"]:
        raise RuntimeError("jextract distribution identity differs from the accepted archive")
    native_output.mkdir(parents=True, exist_ok=True)
    header = native_output / "mxc.h"
    command([cbindgen, "--config", str(HERE / "cbindgen.toml"), "--crate", "mxc_ffi",
             "--only-target-dependencies", "--output", str(header), str(source / "src/ffi/mxc_ffi")])
    preprocessed = preprocess(header, windows=runtime == WINDOWS)
    reconcile(header.read_text(encoding="utf-8"), preprocessed, abi, windows=runtime == WINDOWS)
    raw = native_output / "jextract-raw"
    # The portable classes expose the union of reviewed declarations. Windows
    # probes are only looked up by the runtime on Windows.
    options = ["--target-package", PACKAGE, "--header-class-name", "MxcAbi",
               "--define-macro", "MXC_WINDOWS=1"]
    functions = runtime_functions(abi, windows=True)
    for entry in abi["entries"]:
        option = None
        if entry["id"] in functions:
            option = "--include-function"
        elif entry["kind"] == "repr_c_struct":
            option = "--include-struct"
        elif entry["kind"] == "constant":
            option = "--include-constant"
        elif entry["kind"] == "callback":
            option = "--include-typedef"
        if option:
            options.extend([option, entry["id"]])
    extract_java(extractor, options, header, raw, runtime)
    raw_sources = {p.name: p.read_text(encoding="utf-8") for p in (raw / PACKAGE.replace(".", "/")).glob("*.java")}
    normalized = normalize(raw_sources, abi)
    destination = output / PACKAGE.replace(".", "/")
    destination.mkdir(parents=True, exist_ok=True)
    for obsolete in destination.glob("*.java"):
        obsolete.unlink()
    for name, text in normalized.items():
        (destination / name).write_text(text, encoding="utf-8")
    inventory = descriptors(abi)
    inventory.update({"abiManifestSha256": fingerprint, "provenance": provenance,
                      "headerSha256": hashlib.sha256(header.read_bytes()).hexdigest(),
                      "sources": {name: hashlib.sha256(value.encode()).hexdigest()
                                  for name, value in sorted(normalized.items())}})
    (native_output / "descriptors.json").write_text(json.dumps(inventory, indent=2, sort_keys=True) + "\n")
    (native_output / "native-abi.json").write_text(json.dumps(abi, sort_keys=True, separators=(",", ":"), ensure_ascii=True))
    verify_source(source)
    return inventory


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source")
    parser.add_argument("--output", type=Path, default=ROOT / "modules/mxc/target/generated-sources/mxc-ffi")
    parser.add_argument("--native-output", type=Path, default=ROOT / "target/generated-native/mxc-ffi")
    args = parser.parse_args()
    try:
        inventory = generate(source_root(args.source), args.output.resolve(), args.native_output.resolve())
        print(json.dumps({"functions": len(inventory["functions"]), "classes": len(inventory["sources"]),
                          "abiManifestSha256": inventory["abiManifestSha256"]}))
        return 0
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        print("ABI generation failed: " + str(error), file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stderr:
            print(error.stderr, file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
