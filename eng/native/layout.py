"""Execute layout observations compiled from the exact native build's Rust types."""
from __future__ import annotations

import os
from pathlib import Path
import re

from source import PINS, command, sha256


def native_layout_probe(output: Path, abi: dict, library: Path, rustc: str = "rustc") -> dict:
    structures = [entry for entry in abi["entries"] if entry["kind"] == "repr_c_struct"]
    if len(structures) != 5 or sum(len(entry["lp64_layout"]["fields"]) for entry in structures) != 20:
        raise RuntimeError("The reviewed native layout cohort must contain five structures and twenty offsets")
    compiler = command([rustc, "--version", "--verbose"])
    if compiler.splitlines()[0].split()[1] != PINS["rustVersion"]:
        raise RuntimeError("Native layout compilation requires the fixed Rust compiler")
    dependencies = library.resolve().parent / "deps"
    rlib = dependencies / "libmxc_ffi.rlib"
    host_dependencies = library.resolve().parents[2] / "release/deps"
    if not rlib.is_file() or not host_dependencies.is_dir():
        raise RuntimeError("Native layout observation requires the exact explicit-target build's rlib and host proc-macro dependencies")
    output.mkdir(parents=True, exist_ok=True)
    source = ["use std::mem::{size_of, align_of, offset_of};", "use mxc_ffi::*;", "fn main() {"]
    expected = []
    for entry in structures:
        name, layout = entry["id"], entry["lp64_layout"]
        fields = [field["name"] for field in layout["fields"]]
        if any(re.fullmatch(r"[A-Za-z_]\w*", identifier) is None for identifier in [name, *fields]):
            raise RuntimeError("Native layout inventory contains a non-identifier")
        pattern = name + " " + " ".join(["{}"] * (2 + len(fields)))
        expressions = [f"size_of::<{name}>()", f"align_of::<{name}>()"]
        expressions += [f"offset_of!({name}, {field})" for field in fields]
        source.append('    println!("' + pattern + '", ' + ", ".join(expressions) + ");")
        expected.append(name + " " + " ".join(map(str, [layout["size"], layout["alignment"]]
                                                 + [field["offset"] for field in layout["fields"]])))
    source.append("}")
    probe_source = output / "native-layout.rs"
    executable = output / ("native-layout.exe" if os.name == "nt" else "native-layout")
    probe_source.write_text("\n".join(source) + "\n")
    arguments = [rustc, "--edition=2021", str(probe_source), "--extern", "mxc_ffi=" + str(rlib),
                 "-L", "dependency=" + str(dependencies), "-L", "dependency=" + str(host_dependencies),
                 "-o", str(executable)]
    if os.name == "nt":
        arguments.append("-Ctarget-feature=+crt-static")
        # A standalone rustc invocation does not inherit the target Cargo
        # build scripts' native import-library search locations.
        prefix = "cargo:rustc-link-search=native="
        searches = {line.removeprefix(prefix) for log in
                    dependencies.parent.glob("build/windows_x86_64_msvc-*/output")
                    for line in log.read_text(encoding="utf-8").splitlines() if line.startswith(prefix)}
        if not searches or any(not Path(path).is_absolute() or not Path(path).is_dir() for path in searches):
            raise RuntimeError("Native layout compilation needs the Windows import-library paths from the target build")
        for path in sorted(searches):
            arguments.extend(["-L", "native=" + path])
    command(arguments)
    observed = command([str(executable.resolve())]).splitlines()
    if observed != expected:
        raise RuntimeError("Actual source-derived Rust layout differs from the reviewed 64-bit ABI: "
                           + repr(observed))
    print("Native layout: five actual structure sizes/alignments and twenty field offsets passed")
    return {"structures": 5, "offsets": 20, "observed": observed, "compiler": compiler.strip(),
            "command": arguments, "sourceSha256": sha256(probe_source), "probeSha256": sha256(executable),
            "nativeLibrarySha256": sha256(library), "nativeRlibSha256": sha256(rlib)}
