# Linux stream allocation checks

`python3 eng/ci/run.py --check mxc-streams` runs the controlled POSIX suite and
real full-duplex backend tests on the JVM and Native Image. The allocation
fixture transfers three genuine descriptors and emits data on stdout. Its
16 MiB endpoint capacity is an allowed SDK setting. In a 14 MiB heap, the
next 16 MiB backing array cannot fit. The previous 8 MiB queue leaves room
for cleanup, for the consumer to discard unread data and for another public
SDK call. The check verifies the kernel's open and closed fd states, an
`IO_ERROR` retaining the original `OutOfMemoryError`, the first telemetry
query on a fresh client and final resource counts. An independent GraalVM
allocation diagnostic in a disposable process identifies the failed allocation
in `StreamEndpoint.grow`. Normal recovery runs use the same executable.

## Outstanding Native Image heap exhaustion case

The Debian 13 x86_64 run of GraalVM CE 25.6.5.1+2.1 (Native Image 25.0.5.1) also exercised two unread 16 MiB
output queues in a 32 MiB native-image heap. Both filled queues can consume
the whole heap alongside runtime overhead. After the output consumer released
its unread buffers, the kernel showed all transferred descriptors closed. In
one run out of the first 102 independent processes, a subsequent public
`Mxc.telemetry().needsConsentPrompt()` stalled. The VM thread dump placed the
calling thread in interpreted FFM downcall binding, waiting on
`java.lang.invoke.MethodTypeForm.setCachedInterpretEntry`. The dump did not
identify the previous monitor owner. This severe case remains unqualified.
A retest needs the bounded double-output workload, a first-use public native
query after cleanup, repeated fresh processes, physical fd evidence and a
thread dump on any stall. Record the exact GraalVM build and candidate hash.

Run `python3 tests/lifetime/run_suite.py --suite io-dual-output-pressure --native-image`
from the repository root to repeat the observation against the selected candidate.
The driver runs up to 150 fresh 32 MiB processes. A stall saves a thread dump in
the ignored runtime suite output and exits 1. When all runs finish it reports
that the stall was not observed and exits 0. Independent review retains the
historical stall and evaluates retesting evidence. The diagnostic is separate from the 14 MiB precise-growth gate.
