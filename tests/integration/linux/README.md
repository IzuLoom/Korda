# Actual Linux parity gate

Run the registered check from the product root.

```bash
python3 eng/ci/run.py --check mxc-linux-tests
```

`MXC_CANDIDATE_JAR` selects the reviewed main JAR. `MXC_CANDIDATE_SHA256`
pins the digest used by the local consumers. The driver verifies
both embedded resource families, executes the selected family only, and records
the actual kernel, CPU, libc, OpenSSL, tools, namespace limits and process security
state. One matching Linux host supplies the current integration evidence.
Promotion requires a matching runtime execution on each supported CPU using
the same main JAR.

The JVM corpus uses the product's JUnit 6.1.3 test dependencies and standard
Platform launcher. The image entry point executes the same assertions without
JUnit discovery. Native Image uses `-O2 -march=compatibility`; all resource and
FFM registration comes from the candidate SDK. No tracing agent or substitute
engine is used. The independently serialized `ctypes` control loads the exact
library bytes extracted from that candidate and replays the exact request JSON
used by Java, including its explicit filesystem and default network policy.

The registered full check requests Bubblewrap, unprivileged LXC and privileged
LXC. Their privileges and network capabilities remain distinct. A missing
executable or privilege yields exit 2. Current-host registration saves each
verified deferral for both requested modes in the receipt. Local integration
requires a positive runnable backend. Explicit backend or mode probes describe
only their requested lanes, and full registration cannot omit a usable backend.
Ordinary hosted integration records
confirmed permission gaps per profile and runs the remaining corpus. When the
runner cannot start any backend, JVM and Native Image still compare the 18
generic lifecycle refusals with the native library. Local acceptance requires
the actual backend behavior. A failed sandbox is classified as a host restriction
only when a separate host probe and the same-policy upstream control agree;
otherwise it fails with exit 1. No branch rewrites the requested policy after
failure. Successful compilation, generic namespace availability or negative
engine calls do not satisfy the positive backend gate.

The corpus includes byte-exact binary pipes, simultaneous input/output, argument
boundaries, nonzero exit, native timeout, observer timeout, forced termination,
inherited Bubblewrap stdio and LXC refusal, one-shot stop and LXC duplicate-name
ownership, file allow/deny/allow controls, merged PTY output, resize, canonical
VEOF and explicit raw input. A short PTY workload exceeds the measured host pipe
capacity while fitting inside a configured Java queue; the child must exit
before a delayed Java reader begins. A second workload exceeds that queue and
asserts backpressure without truncation. Generic local lifecycle refusals are
also compared with the actual native parser. Remote Windows routes are refused
locally and are deliberately never invoked by the reference.

For forced termination and client close, the child writes one distinct readiness
line to each pipe before sleeping. The SDK and direct C replay each wait for
both observed lines before terminating the workload. The forced termination
reader drains to EOF. An explicit client close can close a claimed reader, so
that reader records the bytes delivered up to close. The native replay drains
both descriptors to EOF and compares exact byte counts and hashes. Each case
also requires an interrupted child with a nonzero exit, a clear timeout flag
and the expected SDK termination reason.

`--backend` and `--mode` select a profile and execution mode for diagnosis.
Raw observations and binaries stay in local `target/linux-parity`.
Verification uses private temporary caches and removes the disposable policy
roots after native replay. The security task records the C04/C07 security
controls and dispositions.

The native PTY bridge does not expose every reader failure; observed-byte parity
does not turn that upstream limitation into a stronger error guarantee. Input
flush is not application acknowledgement, and closing a raw terminal's bridge
input is not treated as a portable terminal half-close.

Each parity Native Image receipt binds the source files, compiled classes,
ordered classpath, compiler, options and entry point to the executable SHA-256.
The runner uses a fresh Java classes directory for each invocation. On a cache
hit it rechecks the executable digest before running that image. The
`nativeImage.inputsSha256` field locates the corresponding receipt beneath
`images/` in the local output directory.
