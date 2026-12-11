#!/usr/bin/env python3
"""Generate product-owned finite FFM metadata and paired JPMS resource entries."""

import argparse
import importlib.util
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "eng/native"))
from runtimes import RUNTIME_SETS, library_name

MODULE = "io.github.izuloom.korda.mxc"
TARGET = Path("META-INF/native-image/io.github.izuloom.korda/mxc")
RUNTIME_PACKAGES = tuple(MODULE + ".internal." + name for name in
                         ("ffi.generated", "loading", "lifetime", "async", "process", "io", "pty", "container", "diagnostics"))


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True)


def generate(descriptors, resources, source_resources, output):
    inventory = json.loads(descriptors.read_text())
    spec = importlib.util.spec_from_file_location("mxc_abi_metadata_input", ROOT / "eng/generate/abi/generate.py")
    binding = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(binding)
    abi, fingerprint = binding.canonical_abi(binding.ABI)
    expected = binding.descriptors(abi)
    for name, declarations in expected.items():
        # JSON booleans and integer linker options must retain their types.
        if canonical(inventory.get(name)) != canonical(declarations):
            raise ValueError("AOT input differs from the generated ABI signature inventory: " + name)
    if inventory["abiManifestSha256"] != fingerprint:
        raise ValueError("AOT ABI fingerprint differs from the binding cohort")
    # Keep the portable JAR's finite union of MXC, POSIX and Win32 layouts.
    # The runtime host selects the applicable adapters and their call state.
    downcalls = {canonical(entry): entry for entry in inventory["foreign"]["downcalls"]}
    # The loader's gnu_get_libc_version uses the existing mxc_version
    # descriptor; geteuid is already in the generated POSIX inventory.
    callback = inventory["consentCallback"]
    if callback != {"returnType": "int", "parameterTypes": ["void*", "void*"]}:
        raise ValueError("Unexpected native consent callback signature")
    foreign = {"downcalls": [downcalls[key] for key in sorted(downcalls)],
               "directUpcalls": [{"class": MODULE + ".internal.diagnostics.TelemetryAdapter", "method": "present", **callback}]}
    files = set()
    for root in (resources, source_resources):
        if root.is_dir():
            for path in root.rglob("*"):
                if path.is_file() and not path.is_symlink():
                    relative = path.relative_to(root).as_posix()
                    if relative.startswith("META-INF/korda-mxc/") or relative in {"META-INF/LICENSE", "META-INF/NOTICE"} or relative.startswith("META-INF/licenses/"):
                        files.add(relative)
    index = "META-INF/korda-mxc/expected-runtimes.json"
    if index not in files:
        raise ValueError("Runtime trust audit resource is missing")
    runtimes = set(json.loads((resources / index).read_text())["runtimes"])
    # Validate the whole selected cohort, including qualification-only builds.
    if not any(runtimes == set(cohort) for cohort in RUNTIME_SETS.values()):
        raise ValueError("Incomplete or unknown runtime cohort")
    for runtime in runtimes:
        prefix = "META-INF/korda-mxc/" + runtime + "/"
        library = library_name(runtime)
        if not {prefix + "runtime.json", prefix + "native/" + library} <= files:
            raise ValueError("Incomplete native resources for " + runtime)
    # The root MIT license is also a normal Maven resource copied to META-INF.
    files.add("META-INF/LICENSE")
    entries = []
    for path in sorted(files):
        entries.extend(({"glob": path}, {"module": MODULE, "glob": path}))
    metadata = {"foreign": foreign, "resources": entries}
    output.mkdir(parents=True, exist_ok=True)
    (output / "reachability-metadata.json").write_text(json.dumps(metadata, sort_keys=True, indent=2) + "\n")
    properties = "Args = --initialize-at-run-time=" + ",".join(RUNTIME_PACKAGES) + "\n"
    if "--enable-native-access" in properties or "EnableFallbackCompilation" in properties:
        raise AssertionError("Application native access and compiler workarounds do not belong in dependency defaults")
    (output / "native-image.properties").write_text(properties)
    return {"downcall_descriptors": len(foreign["downcalls"]), "resource_paths": len(files),
            "resource_registrations": len(entries), "direct_upcalls": 1}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--descriptors", type=Path, default=ROOT / "target/generated-native/mxc-ffi/descriptors.json")
    parser.add_argument("--resources", type=Path, default=ROOT / "modules/mxc/target/generated-resources/runtime")
    parser.add_argument("--source-resources", type=Path, default=ROOT / "modules/mxc/src/main/resources")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    print(json.dumps(generate(args.descriptors, args.resources, args.source_resources, args.output or args.resources / TARGET), sort_keys=True))


if __name__ == "__main__":
    main()
