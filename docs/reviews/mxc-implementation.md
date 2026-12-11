# Linux MXC implementation review

**Independent review approved for local Linux integration.** The reviewed local `0.2.0` main JAR from signed commit `dee309426999d014762a22c3969e3ea0dc0bbd71` has SHA-256 `4683c70ddb94dd8acdc57d37940b63bd3cb2ed419f739b2e797d67a47c0a91a6`. [Current review register](mxc-implementation.json) · [Implementation PR](https://github.com/IzuLoom/Korda/pull/31) · [PR CI](https://github.com/IzuLoom/Korda/actions/runs/48757610374) · [Signed merge CI](https://github.com/IzuLoom/Korda/actions/runs/48762778778).

The local rehearsal staged four Maven files with upload disabled, verified three source-timestamped CycloneDX SBOMs and rejected five invalid bundles. The cold consumer exercised JVM and Native Image, each on classpath and JPMS. Rehearsal SHA-256 `096ff166fa7b077039e8bef03bd0142b41bc0ee39e5d6800e77f9843f445fd29`. The signed source retains the prior SDK and performance inputs and reproduces the same candidate JAR. The original measurements below remain attributed to their recorded sources.

6 of six local backend/runtime combinations passed the registered C07.2 cases for a writable child mount beneath a read-only catalog, version-link replacement and live document publication. The receipt table records the source and identity for each run. The declared grants were fixed during the workload. A separate UID 0 Bubblewrap measurement on 7dfedfa4a4462416cd0e910de732a8e73414f66c exercised UDP/53 in JVM and Native Image. The SDK and direct C each returned 0, 9 and 0 across allow, deny and restored allow. Four responses per mode came from the permitted phases. Supplemental index SHA-256 bb4d505f1e3dbf7aa88eefa119d30817480252e304875e238902662f890bff5a. Incoming and host-loopback traffic filtering still lack matching permitted-traffic controls. The LXC root/init descendant limitation and the promotion finding MXC-R08 remain open at their recorded scopes.

| Security source | UID | Profile | Exit | Positive modes | Raw receipt SHA-256 |
| --- | ---: | --- | ---: | ---: | --- |
| `7dfedfa4a4462416cd0e910de732a8e73414f66c` | 1000 | full | 2 | 4 | `ddc0f3da4d39c6c77e69945e4b0be0ec351496840c4bf36722af359d403c13ad` |
| `7dfedfa4a4462416cd0e910de732a8e73414f66c` | 1000 | local-linux-integration | 0 | 4 | `3ba6129d50e16dded42251afa6399cc67c5e9d93601559f36cf01d8df0f149ec` |
| `7dfedfa4a4462416cd0e910de732a8e73414f66c` | 0 | local-linux-integration | 0 | 2 | `e53c1061718fa50a8889674113849587248189ab4d108130aa21ca84d6e62682` |
| `dee309426999d014762a22c3969e3ea0dc0bbd71` | 1000 | full | 2 | 4 | `80fb485ef1cb9ac227c6bc0821ddffa892f13d7618d824cde32a70c2fbd6033c` |

The two registered commands returned 0 for independent review and 0 for local release acceptance. The register identifies their original logs.

## Historical product review at c822c3f8ec13

**Decision at the previous freeze: pending.** The local review identifies product commit `c822c3f8ec1392cdc790da85a27aaefcd55f45c2` and candidate `4683c70ddb94dd8acdc57d37940b63bd3cb2ed419f739b2e797d67a47c0a91a6`. The C07.2 filesystem observations remain incomplete. [Product PR #29](https://github.com/IzuLoom/Korda/pull/29), [PR verification](https://github.com/IzuLoom/Korda/actions/runs/48685543357) and [merge verification](https://github.com/IzuLoom/Korda/actions/runs/48717564701). [Review register](mxc-implementation.json)

### Frozen Linux candidate

The upload-disabled rehearsal built version `0.2.0` from this commit. All four staged files matched this rehearsal's receipt, local bundle and checksums. The main JAR and POM match the signed-core cohort byte for byte. The source and Javadoc archives also match the signed-core rehearsal byte for byte. Three CycloneDX sidecars carry the source commit timestamp. On Debian 13 x86_64, classpath and JPMS JVM and Native Image consumers each loaded the embedded x86_64 ELF from the same main JAR. Rehearsal SHA-256 `e1aaea70faf8da702ca59ca0b5197ae17bd94f36277aea06adca38073194d06b`.

| Rehearsed artifact | SHA-256 |
| --- | --- |
| `mxc-0.2.0-javadoc.jar` | `9151d2d401f07cbba5dfa79dd9d9cad53464ff12b4acd23490991a7fd6489b11` |
| `mxc-0.2.0-sources.jar` | `ee345335bafbfc4938f9c9b7e2e64dcfbb16ad02f0da03bd884cc306c06af3e4` |
| `mxc-0.2.0.jar` | `4683c70ddb94dd8acdc57d37940b63bd3cb2ed419f739b2e797d67a47c0a91a6` |
| `mxc-0.2.0.pom` | `9329dcefd825c610500222e151840aa12084dc802a62b93f6d1a62d946cdf949` |

The review register records 15 supplemental checks run directly on signed commit `c822c3f8ec1392cdc790da85a27aaefcd55f45c2`, their observed results and individual evidence digests. Execution index SHA-256 `eb9c51df6f882dc65565b9364a5eee4dcd8f2493a37f62e396a2af7db5ffd9e7`. The separate signed-core results were measured on `72a8ff9d`, the C07 timings on `a545310a`, and the six compatibility axes on `9f61be80`.

The three C07 local cohorts ran on `a545310a91c051a61d7ab9d34330223020db309f` and supplied the first measured baseline. The 285 series contain 80,340 raw observations under Bubblewrap and both LXC identities. The signed performance merge `c94ab8fa42a76e3c8d18e167b80ef51c135910aa` and frozen commit `c822c3f8ec1392cdc790da85a27aaefcd55f45c2` retain the exact tested performance tree `2798710850a6a11f7f9f5f6e094667981c480ffc`. The frozen rehearsal produced the same main JAR as the measured cohorts. Measurement index SHA-256 `ff1f117a175b06fd4a9d954618be245f9b38e054e0a6819a5715c0f6238bbe20`. [Performance merge verification](https://github.com/IzuLoom/Korda/actions/runs/48683595620).

The exact reviewed 9f61be80 executed all six scoped compatibility axes on UID 1000. The original registered command returned 2, and the Linux profile returned 0. The four artifact identities remained stable. Completed receipt SHA-256 d254b8cf56fb3ea3cffaf088a5a3e69b77a8dd47bcc025cacf817f7be34f3055. Only the AOT privileged-LXC prerequisite remained on UID 1000. The independent root AOT cohort exercised that backend.

The original registered command at 7e09484e under UID 1000 returned 2. Four runnable backend/runtime modes passed. Two privileged LXC modes required root. The receipt records zero assertion failures and 21 pending entries, which include repeated prerequisites across cases. The container store was empty. Signed-source audit SHA-256 c97f01d8dbc8adf5c8738d265b3b7acc952b11f86703d56cb8756e5d5c0085da.

The immutable public API, schema and ABI baseline is
[`810366750845a5e3d43cb3369f6d53475ff4552a`](https://github.com/IzuLoom/Korda-Design/tree/810366750845a5e3d43cb3369f6d53475ff4552a).
The compatibility baseline retains all 2,212 original source dispositions and
763 exact public declarations. Source/API/ABI/Schema counts establish coverage
traceability; actual behavior belongs to each recorded execution gate.

### Concrete findings

| Finding | Correction and revalidation | Current disposition |
| --- | --- | --- |
| MXC-R01: write and close reused the identical IOException, breaking try-with-resources suppression. | Return a fresh observed failure; actual POSIX IO and literal consumer recipes exercised the corrected failure path. | Both frozen-source AOT runs verified distinct primary and suppressed write/close exceptions in the POSIX IO suite. |
| MXC-R02: cleanup success could be reported after an unconfirmed FFM destructor; suppression-disabled errors also lost the cleanup marker. | Retain the native owner, operation admission and arena until confirmed release; preserve a guaranteed private cleanup carrier; public failures must contain detached values. | Independent packaged-SDK regression passed all 18 release-failure assertions. |
| MXC-R03: JSpecify LICENSE differed from its original by one LF. | Restore exact upstream Git blob and SHA-256; independently compare all seven retained notices. Also validate exact SBOM dependency edges and resolved-JAR hashes. | Corrected and independently rechecked. |
| MXC-R04: Stable UI preflight used the wrong JSON location. | Inspect the actual top-level `ui` member; exercise all five UI variants, Stable execution forms and all three explicit Dev schemas before native entry. | Packaged SDK passed 90 Stable and 324 Dev calls with the expected local refusal. |
| MXC-R05: unsupported-platform diagnosis could be obscured by a native-access error. | Select and validate the pure OS/CPU identity before the FFM permission boundary. | Independent OS and CPU refusal controls passed, along with the matching-host native-access control and packaged Native Image loader. |
| MXC-R06 | A cancelled input or closed output could retain queued bytes. The corrected endpoints released reservations during 300 blocked-input and 100 blocked-output cancellations, and a late native read. | Independently rechecked. |
| MXC-R07 | An allocation failure after admitting an operation could retain its lease. A genuine 64 MiB allocation failure on a 32 MiB heap released the operation slot and the native destructor ran once. | Independently rechecked on JVM and Native Image. |
| MXC-R08 | After two unread 16 MiB output queues exhausted a 32 MiB Native Image heap, all three transferred descriptors closed. The next public telemetry call stalled in one of the first 102 fresh processes. The dump showed the caller waiting inside interpreted FFM downcall binding. | Open for promotion. Recheck the double-output workload, physical descriptor closure and first native query after cleanup. |
| MXC-R09 | On a 14 MiB heap a queue could fail to grow after a successful native read. Three JVM runs each lost 65,536 bytes. The corrected IO owner reserves space before consuming readable pipe data. | Three independent JVM replays and the Native Image control preserved all 32 MiB and reported the IO error. R08 remains open. |
| MXC-R10 | A candidate JAR digest or a POM could be substituted at consumer entry points. | Package, schema and independent consumer checks rejected both substitutions. |
| MXC-R11 | The development checkout supplied the SBOM version for an external stamped candidate. | Concurrent checks produced the two expected SBOM subjects and preserved the release outputs. Cold consumers verified the stamped JAR. |
| MXC-R12 | Pending acceptance records could name an unknown integration object. Check each recorded integration against the frozen commit history and require a real commit object. | Unknown, blob and later-than-freeze objects failed; the integrated control record passed. |
| MXC-R13 | Local or staged changes in the requested source checkout could survive release-source validation. Validate committed, staged, tracked worktree and untracked inputs with the two documented review bookkeeping exceptions. | The real Git fixture rejected all four kinds of changed product inputs and accepted ordinary review bookkeeping. |
| MXC-R14 | A verification-only integration could inherit earlier SBOMs after relabelling the rehearsal source commit. Read the reviewed Git timestamp and compare it with the receipt epoch and the three CycloneDX document timestamps. | The genuine 72a8 cohort passed receipt validation. Relabelling it to c94, with or without changing the receipt epoch, returned status 1. |

The native/ABI owner independently reviewed the loader/AOT implementation and
package notices. That review covered original manifest-byte authentication before
JSON parsing, cache ownership and modes, no-follow file operations, atomic
publication and final hash checks, one-classloader native ownership, sticky
post-load failures, complete foreign signatures and paired unnamed/module-qualified
resources. Its source approval is separate from the executing owner's test results.
The Schema/API owner independently reviewed runtime cleanup and used actual SDK
security probes to find the UI preflight defect. Neither owner approved their own
implementation as the independent reviewer.

### Integrated Linux evidence

The 18 core nodes merged in `72a8ff9d48378fe3fbf585b8710ed40e445f560b`.
The local and hosted plans each selected 22 checks in one MXC product job.
The PR and merge checks passed. Hosted CI recorded nine privileged-LXC
deferrals. Debian 13 x86_64, glibc 2.41 and kernel 6.12.63+deb13-amd64
supplied the matching local runtime. The complete 22-check package ran on
the reviewed PR tree. Each identity's executed cases are recorded in the
handoff. [Core PR](https://github.com/IzuLoom/Korda/pull/19) · [Merge CI](https://github.com/IzuLoom/Korda/actions/runs/48616627656) · [Core and JVM handoff](https://github.com/IzuLoom/Korda-Plan/blob/60dde421f185927ae9cb82110370c461bb17ac21/ledger/evidence/batches/Korda-Mxc-01/handoff.md)

The upload-disabled rehearsal on the signed core merge built
`io.github.izuloom.korda:mxc:0.2.0`. The main JAR was
`4683c70ddb94dd8acdc57d37940b63bd3cb2ed419f739b2e797d67a47c0a91a6`.
The embedded ELF SHA-256 values were
`cea014aba544eb1610e603ceb5e6c03f78b1336f8d99c97c8982b4ee8885b57e`
for x86_64 and `08a259663914a0d5193b5a4699a12d2f2168d6a381ca34fb1e9f67c2a6ab297c`
for AArch64. The standalone consumers ran the matching x86_64 bytes on JVM
and Native Image in classpath and JPMS modes. The frozen-source rehearsal is recorded above.

The JVM tests merged in `3fd2cc7cb6afde8583964ee6562a5d8d52d9c029`.
UID 1000 and UID 0 each passed 14 scoped tests and ran independent
classpath and JPMS consumers using this 0.2.0 JAR. The original full command
under UID 1000 returned 2 for seven privileged-LXC prerequisites.
[JVM PR](https://github.com/IzuLoom/Korda/pull/23) · [Merge CI](https://github.com/IzuLoom/Korda/actions/runs/48620963616)

Linux parity merged in `a4f84e26e0a49f49569694067801c6ff4d94472a`.
The SDK and pinned C engine agreed in 20 Bubblewrap and 19 cases per LXC
profile on each VM. Each of the six combinations also passed 18 lifecycle
refusal pairs. The UID 1000 registered command returned 2 with four completed
lanes and the two specific root prerequisites. A UID 0 run completed the two
privileged-LXC lanes. [Linux parity PR](https://github.com/IzuLoom/Korda/pull/25) · [Merge CI](https://github.com/IzuLoom/Korda/actions/runs/48624564139)

On Debian 13 x86_64, glibc 2.41, the 18 registered component commands at `72a8ff9d48378fe3fbf585b8710ed40e445f560b` returned ten 0 results and eight status-2 privileged-LXC prerequisites under UID 1000. The associated AOT candidate ran 13 suites under UID 0. Five published backend and PTY examples exercised Bubblewrap with classpath and JPMS consumers. [Plan handoff](https://github.com/IzuLoom/Korda-Plan/blob/aad965c2898ecc4848146b0176895b38510ee20a/ledger/evidence/batches/Korda-Mxc-01/handoff.md)

Security merged in `7e09484e7e33791be1cef8f34c1cb732fa335e83`. Both local identities ran the reviewed `291e542db7d1984f192ba7f41a379226376bae30` tree. Four ordinary-UID and two root-UID scoped JVM/Native Image modes passed, including the backend-failure controls. The five release labels cover three C07.2 filesystem observations, the missing permissive packet control and the upstream LXC root/init limitation. [PR #26](https://github.com/IzuLoom/Korda/pull/26), [PR checks](https://github.com/IzuLoom/Korda/actions/runs/48636877066) and [merge checks](https://github.com/IzuLoom/Korda/actions/runs/48643319798).

C07 group 2 has actual coverage of path spelling, a fixed in-volume alias, read-only and writable mounts, and document replacement inside a granted directory. Those observations leave the driver's three stronger path-change and traversal cases open. Group 3 records that Bubblewrap and privileged LXC refuse both permissive ingress fields with native status 12 and restore the applicable control with status 0. Packet filtering lacks a matching permitted-traffic control. Unprivileged LXC records its network-policy privilege prerequisite.

C04 describes a limitation on LXC root/init descendant containment. On source `842bc4c0645f0089c7655e7d13c71c7bafecf95f` and this same JAR, two subordinate-ID LXC SDK modes and their matched native controls observed a guest-root workload distinct from guest PID 1 in the same PID namespace. This supports the group 6 limitation disclosure. Stronger descendant enforcement remains unobserved. [Security task](https://github.com/IzuLoom/Korda-Plan/blob/8e85b9db26627b55f848b61522680a04bfce6f79/docs/mxc/tasks/MXC-SECURITY-TESTS.md#L37), [C04](https://github.com/IzuLoom/Korda-Design/blob/302002758edd3a49a0dff7180820f0382f74d96f/docs/mxc/contracts/MXC-C04-schema-security-linux.md#L253) and [C07](https://github.com/IzuLoom/Korda-Design/blob/302002758edd3a49a0dff7180820f0382f74d96f/docs/mxc/contracts/MXC-C07-testing-product-ci.md#L79).

Compatibility merged in `509219314095591a8ce01f6c94e4338c65a8786c`. The first six-axis run used `a117da71`. The synchronized revision `9f61be80` also passed all six axes in the local Linux profile. The synchronized `9f61be80` passed source-bound ABI verification and reproduced its commit-stamped Maven SBOM twice. Both its PR and merge CI passed. [PR #24](https://github.com/IzuLoom/Korda/pull/24), [PR checks](https://github.com/IzuLoom/Korda/actions/runs/48644344738) and [merge checks](https://github.com/IzuLoom/Korda/actions/runs/48663093378).

Performance merged in `c94ab8fa42a76e3c8d18e167b80ef51c135910aa`. Its merge CI passed. At `a545310a91c051a61d7ab9d34330223020db309f` the same 0.2.0 JAR completed C07 on bubblewrap, lxc-privileged, lxc-unprivileged, with 95 series and 26,780 observations per completed local cohort. The three local cohorts contain 285 series and 80,340 observations in total. The host sampler has a recorded gap during Bubblewrap. The workload driver completed and its raw samples were independently checked. Combined receipt SHA-256 ff1f117a175b06fd4a9d954618be245f9b38e054e0a6819a5715c0f6238bbe20. Hosted UID 1001 measured Bubblewrap and unprivileged LXC. It recorded the privileged-LXC requirement. [PR #28](https://github.com/IzuLoom/Korda/pull/28), [PR checks](https://github.com/IzuLoom/Korda/actions/runs/48626079735) and [merge checks](https://github.com/IzuLoom/Korda/actions/runs/48683595620).

The measured summaries record `no_frozen_baseline`. The frozen product commit and its measured baseline are recorded above. Future same-host comparisons investigate reproducible p95/throughput regressions exceeding 20% across three runs. [Performance task](https://github.com/IzuLoom/Korda-Plan/blob/8e85b9db26627b55f848b61522680a04bfce6f79/docs/mxc/tasks/MXC-PERFORMANCE.md#L55) and [C07](https://github.com/IzuLoom/Korda-Design/blob/302002758edd3a49a0dff7180820f0382f74d96f/docs/mxc/contracts/MXC-C07-testing-product-ci.md#L140).

The independent reviews in the register preserve the findings at their original source revisions. The findings table records the subsequent cleanup, UI and platform corrections. The streams and performance results apply to this candidate. R08 remains open for promotion.

### Historical heap and IO findings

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

Both registered formal commands returned 2 with the remaining security disposition. Their log identities are recorded in the review register.

### Reproduction and final approval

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
MXC_RELEASE_REHEARSAL="/path/to/rehearsal.json" python3 eng/ci/run.py --check mxc-release-acceptance
```

Final approval requires integrated acceptance dependencies, applicable lanes of
the local Linux integration profile on the recorded host with UID-specific evidence, reviewed correction revalidation, exact source/artifact associations,
successful planned PR checks plus `CI / Verification`, and merge-commit CI.
The [local release procedure](../releases/README.md) separately preserves the
unsigned/signed distinction. No record here authorizes promotion, tagging or
remote package publication.
