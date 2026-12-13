# MXC compatibility baseline and upgrade policy

This guard binds the complete SDK candidate to Design
[`810366750845a5e3d43cb3369f6d53475ff4552a`](https://github.com/IzuLoom/Korda-Design/tree/810366750845a5e3d43cb3369f6d53475ff4552a/docs/mxc)
and Microsoft MXC `v1.1.0`, full source commit
`c66201839d63cae2239db5e92f1f1d6076cf5181`. It does not auto-upgrade an upstream
pin or infer compatible native ABIs from a semantic version string.

The reviewed baseline contains every source disposition: 1,339 upstream API
rows, 785 schema rows and 88 ABI rows. Each records its exact source ID, original
row fingerprint, disposition, public Java targets and task/test owners. A mapped
source row is traceability, not proof its behavior test passed. Complete acceptance
also requires the graph's integrated ABI, Schema, Dev, packaging and CI evidence.

## Independent axes

| Axis | Guard and required upgrade work |
| --- | --- |
| C ABI | Complete canonical ABI manifest, 48 Linux exports, carriers/options/callback, probed LP64 layouts. Regenerate header/FFM/AOT and rerun actual C/Rust/Java probes. |
| Schema | Original bytes of all three versioned schemas, sorted cohort identity, generated validators and 785-row independent draft-07 corpus. Review wire presence/default/security changes explicitly. |
| Public Java | All 86 types and 763 exact catalog symbols, record components, sealed sets, signatures, constants, immutable defaults and strict Javadoc. Recompile complete Java25/Kotlin2.5.0 consumers. |
| Native Image | Descriptor identity including POSIX options and static callback, paired unnamed/named resource registration, runtime initialization. Build and execute both modes from the same candidate. |
| Maven/native cohort | Parent-free sole product POM, effective version and exact native manifests/files, compiled trust values, both architectures and artifact SHA-256. Repeat clean-cache consumption and tamper failures. |

The fingerprint recipes are deliberately distinct. ABI hashes the entire strict
JSON value in compact sorted-key ASCII form with no final newline. Schema hashes
the version-sorted array of original-file SHA-256 values using that compact form.
Runtime-manifest trust hashes the exact original bytes, so whitespace changes the
trusted identity. The public declaration recipe hashes the ordered `{id,signature}`
array with the prescribed key order and a final LF. These hashes are not interchangeable.

## Explicit breaking 0.x migration

The published `io.github.izuloom.korda:mxc:0.1.0` is the Hello bootstrap, with
`HelloWorld.greeting()` and `HelloWorld.main(String[])`, and no MXC runtime.
The proposed first complete SDK `0.2.0` removes that class. Compatibility checks
resolve the original immutable release, verify its published POM/JAR hashes, run
its old consumer, then require that consumer to fail against the new candidate
for the intended missing-type diagnostic. They never republish or rewrite it.

The unpublished research declaration `RuntimeInfo.classifier()` became
`runtimeId()`. A dedicated negative fixture must reject `classifier()` while the
full current catalog compiles. No released SDK API is claimed for that earlier
research spelling. Current declaration identity is
`17aa1f6c4191d237b67a6669e843d0f7e22c6d0dcab8347708d314b7c380261e`.

Changes to defaults, schema unknown-field behavior, unsupported isolation routes
or cleanup guarantees require compatibility review even if compilation succeeds.
Discovery identifier values can retain unknown wire spellings where the catalog
permits them; request versions/fields and execution scope remain closed. Future
platform support retains the same product coordinate and needs its own reviewed
runtime/host matrix. Current Linux evidence cannot establish another platform.

Raw logs, generated probes, executable images and candidate JARs remain local
build output. The unified Plan handoff records actual commands, exact SHA-256,
PR/merge/CI identities and any blocked host conditions without relabeling
mechanism or compilation evidence as complete product acceptance.
