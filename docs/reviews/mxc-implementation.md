# Linux MXC implementation review

**Decision: pending.** The implementation and its executed subgates are useful
engineering evidence, but the remaining nodes have not received full integrated
product acceptance. The [maintained record](mxc-implementation.json) enumerates
all 29 task commands, known outcomes, independent findings and retest conditions.
`eng/release/check-review.py` validates its consistency; that program is not an
independent reviewer and cannot turn an unavailable lane into approval.

The immutable public API, schema and ABI baseline is
[`810366750845a5e3d43cb3369f6d53475ff4552a`](https://github.com/IzuLoom/Korda-Design/tree/810366750845a5e3d43cb3369f6d53475ff4552a).
The compatibility baseline retains all 2,212 original source dispositions and
763 exact public declarations. Source/API/ABI/Schema counts establish coverage
traceability; actual behavior belongs to each recorded execution gate.

## Concrete findings

| Finding | Correction and revalidation | Current disposition |
| --- | --- | --- |
| MXC-R01: write and close reused the identical IOException, breaking try-with-resources suppression. | Return a fresh observed failure; actual POSIX IO and literal consumer recipes exercised the corrected failure path. | Corrected; final cohort rerun remains part of integrated acceptance. |
| MXC-R02: cleanup success could be reported after an unconfirmed FFM destructor; suppression-disabled errors also lost the cleanup marker. | Retain the native owner, operation admission and arena until confirmed release; preserve a guaranteed private cleanup carrier; public failures must contain detached values. | Independent packaged-SDK regression passed all 18 release-failure assertions. |
| MXC-R03: JSpecify LICENSE differed from its original by one LF. | Restore exact upstream Git blob and SHA-256; independently compare all seven retained notices. Also validate exact SBOM dependency edges and resolved-JAR hashes. | Corrected and independently rechecked. |
| MXC-R04: Stable UI preflight used the wrong JSON location. | Inspect the actual top-level `ui` member; exercise all five UI variants, Stable execution forms and all three explicit Dev schemas before native entry. | Packaged SDK passed 90 Stable and 324 Dev calls with the expected local refusal. |
| MXC-R05: unsupported-platform diagnosis could be obscured by a native-access error. | Select and validate the pure OS/CPU identity before the FFM permission boundary. | Independent OS and CPU refusal controls passed, along with the matching-host native-access control and packaged Native Image loader. |
| MXC-R06 | A cancelled input or closed output could retain queued bytes. The corrected endpoints released reservations during 300 blocked-input and 100 blocked-output cancellations, and a late native read. | Independently rechecked. |
| MXC-R07 | An allocation failure after admitting an operation could retain its lease. A genuine 64 MiB allocation failure on a 32 MiB heap released the operation slot and the native destructor ran once. | Independently rechecked on JVM and Native Image. |
| MXC-R08 | After two unread 16 MiB output queues exhausted a 32 MiB Native Image heap, all three transferred descriptors closed. The next public telemetry call stalled in one of the first 102 fresh processes. The dump showed the caller waiting inside interpreted FFM downcall binding. | Open. Recheck the double-output workload, physical descriptor closure and first native query after cleanup. |
| MXC-R09 | On a 14 MiB heap a queue could fail to grow after a successful native read. Three JVM runs each lost 65,536 bytes. The corrected IO owner reserves space before consuming readable pipe data. | Three independent JVM replays and the Native Image control preserved all 32 MiB and reported the IO error. R08 remains open. |
| MXC-R10 | A candidate JAR digest or a POM could be substituted at consumer entry points. | Package, schema and independent consumer checks rejected both substitutions. |
| MXC-R11 | The development checkout supplied the SBOM version for an external stamped candidate. | Concurrent checks produced the two expected SBOM subjects and preserved the release outputs. Cold consumers verified the stamped JAR. |

The native/ABI owner independently reviewed the loader/AOT implementation and
package notices. That review covered original manifest-byte authentication before
JSON parsing, cache ownership and modes, no-follow file operations, atomic
publication and final hash checks, one-classloader native ownership, sticky
post-load failures, complete foreign signatures and paired unnamed/module-qualified
resources. Its source approval is separate from the executing owner's test results.
The Schema/API owner independently reviewed runtime cleanup and used actual SDK
security probes to find the UI preflight defect. Neither owner approved their own
implementation as the independent reviewer.

## Current Linux candidate

Korda PR #19 contains the SDK source. The local build used Java 25, pinned
Microsoft MXC v1.1.0 and an effective POM version of `0-SNAPSHOT`. The tested
JAR SHA-256 was `f0c66b2e3debe45c0e09a70914d04d263ecdf5a7e14b8743516d02eb9a3245b0`.
The host was Debian 13, x86_64, glibc 2.41, kernel `6.12.63+deb13-amd64`.
The package contained both inspected native resources.

The API, Dev, platform, telemetry and independent consumer checks passed.
Bubblewrap JVM and Native Image matched the upstream engine in 20 cases and
18 lifecycle refusal pairs. Unprivileged LXC passed 19 cases and 18 lifecycle
refusal pairs in each mode. With the host’s privileged LXC identity, the
SDK and pinned C engine also passed 19 cases and 18 lifecycle refusal pairs
in each mode at test commit `75667881c70f2233e9fcd816f810340e63a66eca`.
All six lanes used the candidate above. The matching x86_64 library SHA-256
was `cea014aba544eb1610e603ceb5e6c03f78b1336f8d99c97c8982b4ee8885b57e`.

A candidate that rethrew `OutOfMemoryError` directly from the POSIX FFM
boundary changed only `Posix.class`. Three diagnostics on each candidate
placed the first failed allocation in the interpreted native read. The fourth
fresh process for the variant stalled after the descriptors closed, at the
same first telemetry binding. The variant was rejected. The R09 candidate
`80f4ba08ffc746753cc89aea810a0021ecfb8eb7d8cc69ab30bbd28a8f0f717b`
preserved the output bytes. Its double-output probe still encountered R08 on
the 94th fresh process. Its first-failure diagnostics pointed to POSIX poll.
The independent reviewer rated this a high-impact availability risk and left
it open for promotion. C03 and C07 require progress during real full-duplex
work, physical release and constrained-heap measurements. The reviewed case
starts a new native call after exhausting the VM heap with two unread queues.
A stall during required cleanup or at an ordinary workload budget would block
integration. Every required integration gate still needs its own passing result.

The schema reviewer compared all 489 JAR entries with the local `0.2.0`
rehearsal candidate `4683c70ddb94dd8acdc57d37940b63bd3cb2ed419f739b2e797d67a47c0a91a6`.
Ten entries changed through the Maven version stamp and its manifest trust
values. The native libraries, IO and telemetry implementation, and AOT resources
were byte-identical. The reviewer also verified the original Native Image build
command, ordered classpath, executable, frozen workload and thread dump. The
review record retains their digests. R08 remains applicable to the stamped JAR.
The stall was observed on `80f4ba08`. Its occurrence on `4683c70d` is untested.

Independent reviewers verified operation lease unwind on an actual allocation
failure, direct reader close during a native read and cancellation with a full
input queue. The machine-readable review records findings and their retest
conditions. Formal review requires the integrated source and its passing checks.
The one-host integration profile is specified in
[Design C07 revision 5](https://github.com/IzuLoom/Korda-Design/blob/59761bcdc01911fa4dd3f87403252e9981da53e5/docs/mxc/contracts/MXC-C07-testing-product-ci.md).

## Reproduction and final approval

Run each command in the JSON record from the repository root with the pinned
toolchain/source inputs. Use `MXC_CANDIDATE_JAR` and its POM/version/SHA-256
companions to exercise one immutable candidate. Driver-specific subgate options
are explicitly labelled and do not approve the full registered command.

```bash
python3 eng/ci/run.py --check mxc-loader
python3 eng/ci/run.py --check mxc-jvm-tests
python3 eng/ci/run.py --check mxc-aot
python3 eng/ci/run.py --check mxc-linux-tests
python3 eng/ci/run.py --check mxc-security-tests
python3 eng/ci/run.py --check mxc-packaging
python3 eng/ci/run.py --check mxc-review
python3 eng/ci/run.py --check mxc-release-acceptance
```

Final approval requires integrated acceptance dependencies, all actual declared
lanes, reviewed correction revalidation, exact source/artifact associations,
successful planned PR checks plus `CI / Verification`, and merge-commit CI.
The [local release procedure](../releases/README.md) separately preserves the
unsigned/signed distinction. No record here authorizes promotion, tagging or
remote package publication.
