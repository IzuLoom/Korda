# Releasing a product

The MXC SDK is currently in the local candidate phase on `mxc`. Follow the
[local candidate procedure](releases/README.md) to build, install, consume and
rehearse an upload-disabled bundle. The current work does not promote a branch,
create tags, sign with a publishing identity or send packages to Maven Central.

## Product and version

The canonical [product registry](../products.json) contains one MXC package:
`io.github.izuloom.korda:mxc`. Its parent-free POM and main, sources and Javadoc
JARs form the public artifact set. The main JAR contains Stable and explicit Dev
APIs, automatic AOT configuration and the GNU/Linux x86_64, Apple Silicon
macOS and Windows x64 runtime resources. The root Maven reactor is not a public dependency. The SDK is a library
with no `Main-Class`; independent Java/Kotlin applications own their entrypoints.

Committed development POMs remain `0-SNAPSHOT`. A disposable candidate checkout
uses `scripts/ci/set-release-version.sh mxc VERSION` once, before native builds,
manifest hashes and compiled trust. The effective product POM supplies every
runtime SDK version. The proposed `0.2.0` migration removes the old Hello API and
requires a new reviewed version; immutable `0.1.0` is retained only as historical
publication and compatibility evidence.

## Local evidence before publication

The [release driver](../eng/release/check.py) consumes the same exact source and
artifact cohort as independent review, package consumption and all applicable
JVM/AOT and backend gates. Local platform qualification requires the embedded
native resource and real execution on the matching host. Record each unavailable
backend with its observed prerequisite and retest condition. Full publication
qualification requires execution of the same combined main JAR on Linux x86_64,
Apple Silicon macOS and Windows x64.

The [local rehearsal](../eng/release/rehearse.py) produces a reviewable unsigned
Central bundle using the retained 0.12.0 plugin with upload disabled. It checks
the four fixed artifacts and checksums, complete notices and the Maven and
Linux-runtime CycloneDX 1.6 sidecars. It also rejects tampered bundle variants. Without
separately authorized signing input, signature acceptance remains pending.

## Retained future publication controls

The existing **Release Product** workflow and compatibility CLIs remain the
canonical future publication route. A separate promotion review from `mxc` to
`main` and separate release authorization are required before using it. Release
selection is product-specific, and the verified annotated tag must agree with
the chosen stable version and reviewed source. The root aggregator, Dev/runtime
classifiers and an extra BOM cannot enter the publish inventory.

The retained signing profile uses Maven GPG Plugin 3.2.8 with the pure-Java `bc`
signer, `bestPractices=true` and `useAgent=false`. The future authorized secret
mechanism supplies `MAVEN_GPG_KEY`, `MAVEN_GPG_KEY_FINGERPRINT` and
`MAVEN_GPG_PASSPHRASE`. The existing Central identity uses `CENTRAL_USERNAME` and
`CENTRAL_PASSWORD`. No token setup is needed for ordinary builds, installation,
consumers or the local rehearsal. Do not put any of these values in source,
command text or logs.

After any separately authorized future publication, canonical public readback
first compares the POM/main/source/Javadoc bytes with the audited candidate,
then invokes the independent SDK JVM consumer against those downloaded bytes.
Its receipt must confirm actual classpath and JPMS integration, source identity
and the main-JAR hash. A missing or blocked consumer fails verification. Empty
old Hello smoke metadata cannot disable SDK gates, and failed SDK verification
cannot fall back to a greeting or `java -jar`.

The sole historical Hello replay is pinned to source
`26191a0c92f611b55055d427abee7ccc61aa5a7e` and four audited `0.1.0` artifact
fingerprints in the canonical release helper. It proves that bootstrap release
only. If a future publication is interrupted, inspect its actual deployment and
artifact identity before resuming the same authorized release. Published Maven
coordinates cannot be replaced; a correction needs a new version and advisory.
