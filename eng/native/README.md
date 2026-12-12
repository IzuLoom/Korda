# Pinned native construction

`pins.json` identifies the unmodified Microsoft MXC source, production feature
set, Cargo lockfile, Rust compiler and supported target triples. Each build checks
the source commit, tracked files and exact lockfile bytes before and
after Cargo, and rejects unreviewed Rust compiler overrides. No engine patches,
test-support feature, dotnetsdk feature or LXC executable sidecar are used.

Provision the fixed source checkouts, Rust 1.93.0, Java 25, Maven wrapper
requirements and the Python packages in `requirements.txt`. Linux x64 needs a
C compiler, binutils and OpenSSL 3 development libraries. Apple Silicon needs
the Apple Command Line Tools. Windows x64 needs an x64 MSVC developer shell
with the Windows SDK. Resolve the locked Cargo inputs before the offline build.

```bash
python3 eng/native/build.py --source /path/to/mxc \
  --runtime-id linux-x86_64 --target-dir /path/to/cargo-target
```

On Apple Silicon, fetch the pinned workspace dependencies once and build the
Darwin runtime on macOS. The build verifies the Mach-O CPU, install name, macOS
deployment minimum, Apple system dependencies and 48 production C exports.

```bash
cargo fetch --locked --manifest-path "$MXC_SOURCE_DIR/src/Cargo.toml"
python3 eng/native/build.py --source "$MXC_SOURCE_DIR" --runtime-id macos-aarch64
python3 eng/package/build.py --source "$MXC_SOURCE_DIR" --runtime-set macos
```

On Windows x64, build the standard MSVC Rust target. The PE verifier checks the
Windows 10.0 deployment minimum, AMD64 DLL format, Windows system imports and
50 production C exports. The DLL links the Visual C runtime statically.

```powershell
cargo fetch --locked --manifest-path "$env:MXC_SOURCE_DIR/src/Cargo.toml"
python eng/native/build.py --source "$env:MXC_SOURCE_DIR" --runtime-id windows-x86_64
python eng/package/build.py --source "$env:MXC_SOURCE_DIR" --runtime-set windows
```

The `linux`, `macos`, and `windows` runtime sets build local qualification JARs.
To assemble one JAR with all three runtimes, place the three verified producer
directories under the same `--native-root` and pass `--runtime-set all`. Run
assembly on a host with the pinned ABI generator and GNU ELF inspection tools
for the Linux input. With no runtime-set option, the package builder selects
the cohort for the local platform.

`build(source, runtime_id, target_dir=None, output_root=None)` is also available
to the sole product assembly owner. Default staged trees are
`modules/mxc/target/native-runtime/<runtimeId>/`. The version comes from Maven's
effective product POM; `MXC_MAVEN_ARGS` supplies normal Maven options when a
build host needs repository or proxy settings. Native and notice hashes are
computed from the final files. The actual ELF supplies the glibc minimum and
DSO inventory. The Mach-O and PE headers supply their deployment versions and
dynamic library inventories. Manifests identify finite prerequisite probes.

The build records the host OS, kernel, CPU and toolchain in
`target/native/<runtimeId>/provenance.json`. The matching-host build runs native
version, backend/platform discovery and repeated deterministic error/free calls.
Preserve the final staged trees while downstream trust generation and
consumption use their hashes.

ELF inspection retains every required symbol version under its supplying DSO,
including OpenSSL and libgcc, and copies those requirements into the runtime
manifest. Provenance binds OpenSSL build information to Cargo's actual target
build-script result and selected version header. The matching-CPU smoke also
queries the OpenSSL runtime reached through the loaded MXC library's dependency
scope.

Cargo always receives an explicit target, the exact checked Rust executable,
disabled wrappers and controlled source-prefix remapping for the upstream
checkout, Cargo dependency cache and Cargo output tree. Rust and C compiler
overrides, including Cargo's alternate compiler and wrapper environment names,
are rejected. The same fixed product-commit epoch is used throughout a gate.
The selected C compiler is pinned into the target's underscore-named `CC_`
variable and its executable hash/version are recorded. Unsupported hyphenated
target selectors and `HOST_CC`/`TARGET_CC` aliases fail instead of silently
changing the compiler represented by provenance. The Rust probe preserves a
proxy's invocation name, queries its sysroot and then verifies and pins the
actual compiler executable. Windows provenance also captures the actual MSVC
linker and Windows resource compiler hashes.

The matching-host gate also performs two fresh builds in distinct source,
dependency-cache and output directories. It copies verified tracked source
bytes, Git objects and the real index; an authentic sparse checkout retains its
normal sparse rules and skip-worktree state. It does not invent an index or
require unrelated history objects. All staged files, including runtime.json
and notices, must match the original build and each other byte for byte. The
shared library is checked for physical producer prefixes. These fresh build
outputs are temporary; their complete inventories remain in local provenance.

## Native SBOM

Build `cargo-cyclonedx` from the exact source pin, rather than assuming the
same-number crates.io package came from that commit. Set
`MXC_CYCLONEDX_SOURCE` to that checkout. `sbom.py` rebuilds the pinned tool with
its immutable lockfile and uses its exact `mxc_ffi` cdylib output:

```bash
python3 eng/native/sbom.py --source /path/to/mxc \
  --runtime-id linux-x86_64 --tool-source /path/to/cyclonedx-rust-cargo
```

The upstream workspace's ordinary Cargo metadata unifies features of unrelated
members, including its schema-generation tool. Feeding that complete workspace
to cargo-cyclonedx would incorrectly count those packages as shipped MXC engine
dependencies. `dependencies.py` therefore obtains the actual target-specific
normal dependency/feature graph using `cargo tree` for the same `mxc_ffi`
manifest and default production features. It checks every selected identity
and edge against immutable offline Cargo metadata. It preserves the package
data and narrows only the workspace view, active production features and normal
dependency edges. Local source package IDs use stable logical paths independent
of the build directory. `metadata_adapter.py` supplies this verified input only
to the tool's exact manifest/target metadata request; it rejects feature changes.

The generated BOM is not pruned or rewritten to hide components. Validation
requires exactly every selected component and dependency edge, the original
registry checksums from Cargo.lock, the verified license expressions, the pinned
tool version and the target property. The only output normalization sets its
timestamp from the fixed product `SOURCE_DATE_EPOCH` (or current product commit
timestamp), removes the optional serial number, and serializes deterministically.
The fixed official CycloneDX 1.6 schema and all references are validated locally.
Native system DSOs stay in runtime manifests because Cargo does not inventory
their host packages. Actual notice text is retained separately; see `notices/`.
Both the engine and SBOM tool check the pinned commit and index and independently
hash every materialized tracked file and verify its type before and after
compilation. Executable bits are checked on hosts that expose them, and Git index
modes are checked on every host. Missing sparse files keep the authentic
upstream index and object identity.

## Matching-host gate

From the Korda repository root, run the native build check.

```bash
python3 eng/build/check_task.py mxc-native-build
```

`MXC_SOURCE_DIR`, `MXC_NATIVE_TARGET_DIR`, `MXC_NATIVE_OUTPUT_ROOT`,
`MXC_CYCLONEDX_SOURCE` and `MXC_CYCLONEDX_TARGET_DIR` locate explicit build
inputs/output directories. The driver builds and executes the local CPU's real
engine, rejects altered native binaries and inventories, regenerates the complete
SBOM twice byte-identically, and tests dependency-omission rejection. Run the
same registered command on each matching host to qualify its platform.
The native gate itself compiles and executes the exact build's Rust types to
measure all five structure sizes/alignments and twenty field offsets against the
reviewed ABI. This does not depend on the later C-header/FFM generator node;
that node adds its independent generated-C and Java comparisons using the same
native observation helper. A deliberately false native layout must fail.
Generated trees, SBOMs, evidence files, fixtures and caches remain build outputs.
