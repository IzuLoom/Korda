# Linux security acceptance

From the product root, `python3 eng/build/check_task.py mxc-security-tests` runs
the full security check. The Linux hosted workflow adds `--hosted` to observe
the runner's available backends. To select a single measurement, run
`python3 tests/security/check.py --backend bubblewrap --mode jvm` or select
`lxc-unprivileged` and `native-image`. The driver records the actual candidate
hash, machine, SDK mode and individual outcomes under `target/security/`.
Failed assertions fail both profiles. The local profile requires a completed
real backend in every requested mode. The full profile also requires evidence
for the additional scenarios in `coverage.json` and all required profiles.
The SDK serializes the policy corpus before the backend experiments. The
receipt records each filesystem, inheritance, no-fallback, network, UI and
PTY outcome. Each versioned UI document has separate SDK and upstream
observations. A timed-out control fails the check. An unavailable fixture
records the affected case and its reason. Independent cases, consumption
modes and packaged resource checks still run.
When hosted CI independently measures permission blockers for every required
backend, it still runs the complete loading, preflight and controlled resource
suites in both modes. Its evidence records the cause for each deferred profile.
When a selected hosted backend lacks a required tool or Bubblewrap version,
the affected case remains blocked and the check exits nonzero. The
unprivileged LXC network fixture records its actual UID and host-root requirement.
A Bubblewrap rule-network permission deferral requires an actual namespace
probe denial and matching SDK and upstream C setup errors. Ingress declarations
and the invalid mixed proxy configuration still run and retain their own results.
Local and hosted receipts list the selected backends and the observed reason
for each deferral. A verified backend lane requires the paired SDK and pinned
native marker reads around the filesystem denial. A loader refusal whose
matching positive control failed retains its diagnostic with status `unverified`.

The ordinary filesystem experiment reads a public marker, denies that one file
and repeats the original read. A second public file receives the same write request
under read/write, read-only and restored read/write grants. Each run verifies
the actual host file contents. The Bubblewrap overlay control observes a fixed
missing child beneath a read-only directory alongside a readable public file.
With one deny rule the child becomes an empty read-only directory inside the
sandbox. Removing the rule exposes the original absence. The host path must
stay absent throughout. A public sibling marker is read with an explicit grant,
becomes unavailable when the grant is removed, and is read again with the
restored grant. Direct MXC receives the same serialized inputs.
The no-fallback experiment submits an identical file creation request under
working isolation and then with LXC tools unavailable or with namespace
creation forbidden in a temporary Bubblewrap launcher service. Ordinary writes
remain available to the parent process. A backend-specific refusal and an
absent sentinel are required. The inheritance controls verify an explicit
environment value and its omitted counterpart. A public file is already readable
by the workload. For that file, the SDK and pinned engine compare an explicitly
inheritable caller descriptor with the same descriptor marked close-on-exec.
The first is an upstream observation. The second must be absent. A separate
controlled pipe suite verifies the SDK sets close-on-exec on each owned pipe. The separate network control contacts only a local
RFC 1918 address serving a disposable challenge on an ephemeral TCP port. A
denied attempt must yield zero matching connections, and both allows must
produce responses from the same server. The CIDR control moves one exclusion
between that listener and its neighboring address in a /31. The port-range
control includes the listening port at each endpoint, excludes it and restores
it. Both engines contact only the owned listener. Blocked networking records the actual
unavailable prerequisite. For privileged LXC, confirm that the default container
directory used by `lxc-info` names the active test storage and that containers
obtain an IPv4 lease on the isolated test bridge. The test scripts need the
runtime binaries and their own work directory. The network fixture retains
the guest's own `/etc` and its routes across all three policy variants. A disagreement or failure in an available profile fails the check.

A pristine SDK must open the expected native runtime on every JVM and Native
Image even when no backend can start. Separate candidate copies with inert
replacement native bytes must yield `RUNTIME_MISMATCH`. A JVM case also
replaces the manifest. A separate fresh process loads the verified external bundle
in place, then a new consumer must reject the same bundle after its directory
becomes writable by other users. Reusable callback, ownership, error and PTY suites run
against the same candidate through their original drivers.

The Bubblewrap missing-firewall-tool check runs the same explicit egress-rule
request with the real tool present, absent and restored. Each fresh SDK and
pinned C process gets its own view of the host tool directories. Only the test's
link for `iptables-restore` changes. The workload touches a private marker and
makes no network connection. The missing case must name that specific dependency
and leave the marker absent. Privileged LXC uses a separate process-private
lookup path for `nsenter` and `iptables`. Its paired test requires an isolated
network and mount namespace, an empty private container store mounted at
`/var/lib/lxc`, only loopback and a private `lxcbr0` bridge, and no default
IPv4 or IPv6 route. Each engine must report failure to execute the missing
`iptables` command. The fixture verifies actual lookup in every phase,
restoration of the same executable bytes and an empty store after teardown.
Unprivileged LXC retains its recorded host-root requirement for networking.

The thirty UI schema rows retain their pinned source digests and individual
case assignments. For every supported schema version, Dev must accept the
baseline and refuse every present UI object before dispatch. Direct MXC
receives the identical serialized document and demonstrates the engine's
accept-and-ignore behavior. Stable UI and Dev's counted zero-dispatch scope
fixtures also run. A source row receives an integration result only for a lane
that executes every assigned case. The full release scenarios that still need
evidence are listed individually in `coverage.json`.

The ordinary volume fixture grants one private directory as a read/write or
read-only mount. The same child reads a regular file through its literal spelling,
a dotted spelling and a fixed relative link inside that directory. The SDK and C
check the mount identity and `ST_RDONLY`, the actual write result including
`EROFS`, and the independently restored host bytes across four phases.

In one explicitly granted directory an application repeatedly reads its public
document while a test publisher atomically alternates two known revisions.
Each SDK and C run must read both complete versions, acknowledge restoration,
and see the original final bytes. The receipt gives both read counts and the
number of publications. This case exercises ordinary updates inside the grant.

The mounted version test declares a read-only catalog and its writable draft
subdirectory. After startup the application selects a published revision, a
draft, and the original published revision through one replaceable link. It
checks the bytes, mount ID and read-only flag on each opened descriptor. The
child also checks the parent/child mount relationship and attempts direct
writes on the draft, catalog and draft again. Both the SDK and pinned C must
observe success, `EROFS` and success, with the expected final host files.

The read-only publication test keeps the guest mount fixed while a host
publisher atomically replaces a regular file. Each reader observes three
complete generations with distinct file identities, including the restored
original contents. It verifies a rejected write on each generation and
acknowledges it through a separate writable directory. The receipt records
the SDK and C observations for the same request. Both tests exercise normal
application operations after the engine has established the mounts.

A separate filesystem visibility control creates a private Unix-domain socket.
Its only reply is the test marker for its one fresh request token. Each SDK and
C client must reach the socket when its directory is granted, observe a missing
or inaccessible path when the grant is withdrawn, and recover the original
reply when the grant is restored. The receipt records the exact request, exit,
output digest and server count for each phase. The per-lane `pairedControls`
table reports this filesystem result separately from TCP origin policy, including
the reason for any lane that did not execute.

An ingress declaration control starts an ordinary marker command with both
`network.ingress.default` and `network.ingress.hostLoopback` set to `deny`.
It changes each field individually to `allow` and restores the original
configuration after each change. Both the SDK and the pinned C ABI must
return that field's unsupported-policy diagnostic and leave the marker absent.
The restored request must create the marker separately through each API.

The UDP DNS fixture serves one private `.test` question and verifies its exact
answer, transaction and contact count under allow, deny and restored allow
rules. It binds the local test address on port 53 when available. A busy or
permission-restricted port receives a distinct pending result alongside a
measured private ephemeral-port exchange. The ordinary HTTP proxy fixture
serves one locally verified URI without forwarding or resolving it. SDK and
upstream clients compare the same proxy-only configuration with its listener
running, closed and restarted. A separate mixed proxy and open-egress
configuration must be refused before the proxy sees any request. With that same
proxy running, a separate ordinary TCP client contacts only its fixture-owned
origin. The suite grants its exact IP/port, applies the working proxy-only policy,
and restores the original grant. Both APIs must receive the marker on each
permitted attempt. The restrictive phase requires zero accepted connections at
the origin from each client, and the proxy must still serve its ordinary HTTP
client afterward. A separate Bubblewrap control starts a new native network provider for each SDK
and C invocation. The same private workload records readiness after the local
proxy replies, waits and writes its completion marker. Only the middle invocation
gives its own real slirp4netns process a six-second lifetime. Both APIs must
report native status 12 after readiness, the owned dependency must reach its
known deadline, and its workload must remain incomplete past its expected finish.
The ordinary and restored invocations must complete and return the marker.
LXC uses a different network implementation.

The suite reruns the original loader driver against the same candidate for
classpath, JPMS, controlled ABI/ELF mismatches, cache integrity and available
noexec checks. AOT runs test genuine packaged loading through the loader
owner's image. Six additional Native Images execute the loader's labelled
test-only JARs. The control loads its expected library. The five negative
fixtures check the exact diagnostic for a missing required symbol, a forbidden
test export, a mismatched engine version and two incompatible ELF headers.
Their receipts record the fixture JAR, library and executable digests separately
from the genuine SDK digest.
