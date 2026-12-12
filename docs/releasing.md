# Releasing MXC

MXC ships as one Maven coordinate, `io.github.izuloom.korda:mxc`. The release
contains its parent-free POM and main, sources and Javadoc JARs. The main JAR
contains the SDK, Native Image metadata and the native libraries and notices
for Linux x64, macOS arm64 and Windows x64.

## Qualify and promote

1. Integrate changes through a PR to `mxc`. Include `[mxc-release]` in the
   leading title scopes for changes to release inputs. The rehearsal stamps a disposable checkout, builds
   the three native libraries and assembles the Maven package once. Each
   platform installs the same four artifacts into a fresh Maven repository
   and runs its JVM and Native Image consumers. [Rehearsal procedure](releases/README.md)
2. Open a separate `mxc` → `main` promotion PR with the `[mxc-all]` title scope. Wait for `CI / Verification`,
   including the release rehearsal, and merge the reviewed promotion.
3. Publish an authorized version by pushing a new annotated tag such as
   `mxc/v0.2.0` on the promoted commit in `main` history. **Actions → Release Product**
   on `main` can also create and validate the annotated tag. The version comes
   from the tag, and the tracked development POM remains at `0-SNAPSHOT`.

The [release workflow](../.github/workflows/release.yml) validates the live
annotation and its commit, builds and verifies the tagged package, and runs
security checks. It requires a matching-host receipt from all three platforms
and checks the candidate's four Maven artifact hashes before signing.

## Sign, publish and verify

The `maven-central` environment supplies `MAVEN_GPG_KEY` as an OpenPGP private
key, `MAVEN_GPG_PASSPHRASE`, and the Central token pair `CENTRAL_USERNAME` and
`CENTRAL_PASSWORD`. An ASCII-armored key or a base64-encoded export is
supported. Keep these values in the environment secrets. The signer produces
and verifies a detached signature and checksums for each of the four tested
files in an isolated keyring. The release uploads that bundle to Maven Central,
downloads and compares all four public files, and runs independent Java
classpath and JPMS consumers before creating the GitHub Release.

If a release stops during publication, check the reported Central deployment
and public artifact state. Rerun only the failed jobs in the same workflow
run so they reuse the verified candidate. A complete byte-for-byte match in
Central goes straight to public verification. A partial publication or hash
mismatch stops the workflow. Publish corrections under a new version.

Version `0.1.0` is the immutable Hello bootstrap. Historical readback requires
its audited source commit `26191a0c92f611b55055d427abee7ccc61aa5a7e` and four
original artifact hashes. The SDK release workflow uses a new version.
