# MXC release rehearsal

Select `[mxc-release]` or `[release]` in the PR title for a dedicated rehearsal.
Both `[mxc-all]` and `[all]` include it. The [CI release rehearsal](../../.github/workflows/build.yml) builds and tests
the Maven package planned for a release. Review the result on the `mxc`
integration PR or the `mxc` → `main` promotion PR. The workflow uses version
`0.2.0` for rehearsal and retains the result as a CI artifact with upload to
Maven Central disabled. See the [release procedure](../releasing.md) for the
annotated-tag route.

1. The version job stamps the parent-free `mxc` POM once. Linux x64, macOS
   arm64 and Windows x64 build and validate their native libraries in parallel
   and retain their CycloneDX SBOMs and native build evidence.
2. The assembly job packages the three runtime trees, notices and Native Image
   metadata in one main JAR. It records hashes for the POM, main, sources and
   Javadoc JARs and retains the Maven SBOM.
3. Each platform installs those four files in a fresh Maven repository. Java
   consumes them on the classpath and module path, and Kotlin consumes them on
   the classpath. GraalVM builds and runs classpath and JPMS executables. Each
   platform records the artifact and loaded native library hashes.
4. The verifier checks the three receipts, Maven inventory, native provenance
   and SBOMs. The signing rehearsal uses a short-lived local GPG key to sign
   the four exact Maven files. It verifies the detached signatures and bundle
   checksums and exercises the public readback consumer with the candidate.

## Run the release stages locally

Use disposable Git checkouts of the same commit on every host. From the
first checkout on Linux, stamp the POM and keep it in a scratch directory
outside the checkout.

```bash
set -eu
release_root=/absolute/path/to/release-rehearsal
version=0.2.0
commit=$(git rev-parse HEAD)
mkdir -p "$release_root/stamp"
python3 eng/release/check_release_pom.py mxc "$version"
cp modules/mxc/pom.xml "$release_root/stamp/pom.xml"
pom_sha256=$(sha256sum "$release_root/stamp/pom.xml" | cut -d' ' -f1)
```

Transfer the stamp and its SHA-256 to each host. Run the stage command from
the root of the matching checkout, using the committed source SHA.

```bash
python3 eng/release/stage.py "$stage" --runtime "$runtime" --version "$version" \
  --commit "$commit" --pom-sha256 "$pom_sha256" --root "$release_root"
```

Use an x64 Visual Studio developer shell and `python` for Windows. The
`--prepare` flag provisions pinned tools for the native and assembly stages
on supported hosts. The consumer stages need Java 25 with GraalVM Native
Image and the platform's native compiler and linker.

| Stage | Host | Scratch directories |
| --- | --- | --- |
| `native` | Linux x64, macOS arm64, Windows x64 | Each host writes its runtime tree and evidence under a fresh `native/`. |
| `assemble` | Linux x64 | Copy all three native outputs into one `native/`. Preserve each runtime folder and merge the distinct files in `native/evidence/`. The stage writes `release/candidate/` and `release/evidence/`. |
| `consume` | Linux x64, macOS arm64, Windows x64 | Copy the same `release/candidate/` to each host. Each stage writes a native-host receipt under `consumers/`. |

Collect the three receipts in `release/consumers/`. On Linux, install the
pinned Python dependencies in a virtual environment. Verify the release
directory and rehearse signing with GnuPG. [Dependency list](../../eng/native/requirements.txt)

```bash
set -eu
verification_output=$(mktemp "$release_root/verification.XXXXXXXX")
GITHUB_OUTPUT="$verification_output" \
  python3 eng/release/verify.py --input "$release_root/release" \
  --version "$version" --commit "$commit"
candidate_digest=$(sed -n 's/^candidate_digest=//p' "$verification_output")
python3 eng/release/product_release.py rehearse mxc "$version" "$release_root/release/candidate" \
  --candidate-sha256 "$candidate_digest" --check-consumer \
  --bundle-output "$release_root/central-bundle.zip"
```

The resulting ZIP contains the four verified Maven files, their checksums and
detached signatures from a temporary rehearsal signing key.

## Reproduce a matching-host build

Provision the native, ABI and Maven inputs for the current system. Supply the
pinned upstream and cargo-cyclonedx checkouts through `MXC_SOURCE_DIR` and
`MXC_CYCLONEDX_SOURCE`. `MXC_MAVEN_ARGS` accepts Maven settings, including
the usual proxy and trust options. [Native build tooling](../../eng/native/README.md) ·
[Consumer setup](../consumers/README.md)

```bash
python3 eng/package/build.py --prepare-only
./mvnw -B -ntp verify
```

Use a working backend on the matching host when recording policy and
performance results. Record the OS, CPU, backend prerequisites, main-JAR hash
and loaded-library hash. On Linux also record the distribution and libc.

## Run the Linux diagnostic rehearsal

The original Linux x64 rehearsal can diagnose local assembly and compatibility.
Supply a commit and stable version.

```bash
python3 eng/release/rehearse.py --commit REVIEWED_MXC_COMMIT --version 0.2.0 --consumer
```

The driver stamps a disposable checkout and builds the Linux x64 runtime.
Each retry uses a fresh directory and the recorded commit. Optional Cargo
target directories reuse compiler inputs. `MXC_RELEASE_NATIVE_ENV` accepts a
JSON map of compiler and pkg-config locations under the key `linux-x86_64`.

The Linux diagnostic stages the four Maven files and the Maven and Linux
CycloneDX SBOMs, and uses the Maven Central plugin in upload-disabled mode to
exercise unsigned bundle assembly. `--consumer` tests classpath and JPMS on
the JVM and with Native Image. It also checks that missing named-module
resource registrations cause the expected runtime lookup failure.

The independent review records describe the original acceptance gates. Use
`MXC_RELEASE_REHEARSAL` to point the diagnostic checker to a local assembly
receipt. [Review notes](../reviews/mxc-implementation.md) ·
[Machine-readable observations](../reviews/mxc-implementation.json)

```bash
python3 eng/build/check_task.py mxc-review
python3 eng/build/check_task.py mxc-release-acceptance
```

The release workflow uses the current three-platform CI receipts and the
verified tag. The [compatibility policy](../../eng/compatibility/upgrade-impact.md)
records the SDK's migration from the archived Hello bootstrap.
