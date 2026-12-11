# MXC local candidate acceptance

The current authorization ends at reviewed integration and testing on `mxc`.
There is one Maven product, `io.github.izuloom.korda:mxc`, with a parent-free POM
and ordinary main, sources and Javadoc JARs. The combined main JAR includes
Stable, explicit Dev, Native Image metadata and native runtimes for GNU/Linux
x86_64, Apple Silicon macOS and Windows x64.

The maintained [independent review](../reviews/mxc-implementation.md) and its
[machine-readable dispositions](../reviews/mxc-implementation.json) distinguish
integrated acceptance, executed subgates and remaining required environments.
For local `mxc` qualification, inspect and exercise the runtime for the matching
host. Record the OS, CPU, backend prerequisites and both the main-JAR and
loaded-library hashes. On Linux also record the distribution and libc. A
policy denial or performance comparison requires a working control on that
backend.

## Reproduce local assembly

Provision the exact native, ABI and Maven inputs described in
[native construction](../../eng/native/README.md) and the
[single-dependency consumer guide](../consumers/README.md). Use the actual host's GNU
binary dependencies and backend capabilities; a Linux distribution name is not
a product gate. Supply the pinned upstream and cargo-cyclonedx source checkouts
through `MXC_SOURCE_DIR` and `MXC_CYCLONEDX_SOURCE`. Java 25, the fixed jextract
archive, cbindgen, Rust, locked Cargo inputs and the x86_64 build environment
must already be available. `MXC_MAVEN_ARGS` accepts ordinary Maven
settings, including an environment's normal proxy and trust configuration.

In a fresh checkout, generate the ABI bindings, Schema validators, runtime
trust constants and package resources before running the Maven reactor.
From the repository root, use the provisioned inputs above with

```bash
python3 eng/package/build.py --prepare-only
./mvnw -B -ntp verify
```

For a versioned Linux x86_64 rehearsal, choose the exact source commit and
candidate version.

```bash
python3 eng/release/rehearse.py --commit REVIEWED_MXC_COMMIT --version 0.2.0 --consumer
```

`0.2.0` is the proposed Hello-removal migration, not a compiled runtime constant.
The driver creates a disposable checkout, invokes the preserved
`scripts/ci/set-release-version.sh` exactly once before native manifests or
compiled trust, and builds the GNU/Linux x86_64 tree plus the ordinary product lifecycle.
The original checkout remains at `0-SNAPSHOT`. A retry allocates a fresh directory and checks out the same recorded source
commit before applying the candidate version. Optional Cargo
target directories reuse validated compiler inputs; they never substitute a
different main JAR for a tested one. `MXC_RELEASE_NATIVE_ENV` accepts a JSON map
of target-specific compiler and pkg-config locations under the key `linux-x86_64`.

The Linux assembly stages the exact four canonical artifacts and two CycloneDX
1.6 sidecars, one for the Maven product and one for the Linux runtime.
Central Publishing Maven Plugin
0.12.0 creates a local bundle with `skipUpload=true`, `autoPublish=false` and
`ignorePublishedComponents=false`. Its endpoint is additionally restricted to
loopback for this rehearsal. No publishing or signing identity is used. Every
artifact byte is compared before and after standard Maven archive goals bind the
main, sources and Javadoc files, and
actual bundle mutations exercise missing attachments, extra products, changed
main bytes and stale checksums. The canonical signed-bundle verifier must reject
the unsigned result.

`--consumer` installs only the product dependency into an initially empty Maven
repository and executes classpath and JPMS JVM/Native Image resource consumers
on the current CPU. It includes the named-resource regression: an image with the
SDK's module-qualified resource registrations removed must compile and then
fail its dynamic resource lookup at runtime. The checker reads the generated
consumer report, verifies its hash and matches the four loaded-library
observations to the native library embedded in the rehearsed JAR. Full publication
qualification requires the combined JAR on every matching host.
The rehearsal directory holds all generated evidence locally.

## Acceptance and signatures

Integrate the acceptance drivers and their dependencies before freezing the
reviewed source commit. Build the candidate and run its gates at that commit.
Record the approval, observed PRs, merge commits and artifact hashes in the two
maintained review records under `docs/reviews`. The reviewed commit identifies
the product and its verification inputs before this bookkeeping update.

Run the registered commands from the product root:

```bash
python3 eng/ci/run.py --check mxc-review
python3 eng/ci/run.py --check mxc-release-acceptance
```

The release checker reuses the canonical CI/release safety suite and the one
product registry. It requires a final independent review of an integrated `mxc`
commit, the lanes required by the selected review profile, the exact four
artifacts, the Maven SBOM, one SBOM per required runtime and successful cold consumers. It reopens
the Central bundle and verifies its contents and checksums against the staged
repository. `MXC_RELEASE_REHEARSAL` identifies the executed local receipt.
Missing evidence for the selected profile yields a pending result. A complete
local Linux candidate can pass the upload-disabled rehearsal while detached
signatures and publication readiness remain pending. The full release profile
requires verified detached signatures.

Signature acceptance is separately pending when authorized signing inputs are
absent. The retained profile is Maven GPG Plugin 3.2.8, `signer=bc`,
`bestPractices=true`, `useAgent=false`. Future authorized signing obtains
`MAVEN_GPG_KEY`, `MAVEN_GPG_KEY_FINGERPRINT` and `MAVEN_GPG_PASSPHRASE` only through
the approved secret mechanism; values never belong in commands, POMs or logs.
The read-only checker can inspect a supplied signed bundle and public keyring
via `MXC_RELEASE_SIGNED_BUNDLE` and `MXC_RELEASE_SIGNATURE_KEYRING`, and requires
the independently recorded fingerprint. An unsigned assembly receipt is never
reported as signed-release validation.

## Compatibility and publication boundary

The immutable `0.1.0` release was the Hello bootstrap at source
`26191a0c92f611b55055d427abee7ccc61aa5a7e`. The SDK removes its `HelloWorld` API
and executable-JAR behavior. Old source/binary consumers require migration;
the compatibility driver actually compiles/runs the audited old release and
verifies that its removed symbols fail against the candidate. The new catalog
is the exact 763-declaration contract, with one module and three exported API
packages. See [compatibility policy](../../eng/compatibility/upgrade-impact.md).

This work does not promote to `main`, create a release tag or publish a package.
The existing future release workflow remains a separately authorized operation
after local acceptance. Public readback must compare all four expected artifact
hashes and run the independent SDK classpath/JPMS integration consumer. The only
Hello route is read-only replay of the exact historical source and audited
publication fingerprints; unknown versions, forged identity or failed SDK gates
cannot select it. The SDK has no `Main-Class` and is never tested with `java -jar`.

An unpublished failed candidate can be discarded locally and rebuilt from a new
reviewed source/version identity. If a future published artifact is defective,
Maven coordinates remain immutable: publish a separately authorized corrected
version and an advisory, never replace existing bytes.
