# Security, Dev and troubleshooting

## Select a usable backend

`platformSupport()` and `availableBackends()` expose discovery and warnings.
A detected executable or advertised capability is not proof that the current
kernel, privilege context and security policy permit execution. Bubblewrap needs
its executable and usable namespaces/seccomp/networking prerequisites. LXC needs
its tools, service/configuration, privileges and an available distribution image.
Host policy failures stay failures; the SDK never retries the workload as an
ordinary host process or globally disables an OS security restriction.

`Containment.process()` resolves to Bubblewrap under this Linux contract. It is
not an unisolated execution mode. Hyperlight is outside this SDK's authoring and
execution support even if a local tool or engine build advertises it. Phase-based
container lifecycle operations are not supported by the pinned local Bubblewrap
and LXC backends. Dev retains structural exact-schema coverage of these routes
so it can report their defined refusal; it does not simulate persistent containers.

Filesystem helper fragments (`availableTools`, `userProfile`, `temporaryFiles`)
compute candidate grants from the supplied environment snapshot. Review the
returned paths before composing your policy; lexical path handling does not
promise canonicalization or protection against every host mount/symlink change.
Environment replacement and overlay preserve ordered entries and do not silently
merge ambient values. Network IP/CIDR policy and an HTTP proxy are distinct
enforcement mechanisms. Host networking limits must be verified on the actual
backend; a proxy-only denial is not evidence that an IP firewall denied access.

LXC's isolation and its supported policy/denial behavior must be assessed with
the same policy and host privileges used in deployment. A successful launch does
not establish every security capability. Exposing a host Unix-domain socket can
give a child access to the service behind that socket; do not describe network
policy as revoking that filesystem-mediated authority. The SDK does not silently
erase unsupported policy fields to make a workload run.

Any Linux `ui` block is refused with `POLICY_VALIDATION` before native execution.
The upstream Linux engine accepts and ignores those fields; SDK refusal prevents
that behavior from being mistaken for enforcement. Nonlocal containment, remote
ID families and Windows/macOS backend blocks are refused with
`UNSUPPORTED_CONTAINMENT` before native execution. Scope refusal takes precedence
over a simultaneous UI block. Schema/phase errors occur before either check.
This also applies to dry-run Dev lifecycle calls.

On Apple Silicon, `Containment.process()` uses Seatbelt. On Windows x64 it uses
ProcessContainer. Query the host before choosing a workload or requesting an
optional feature. Each backend enforces the policy supported on its own OS.

## Explicit Dev usage in the same JAR

Importing `.dev` does not change defaults. `MxcDev.attach(client)` borrows the
same live client and verified cohort; it has no close method or independent
lifetime. `JsonOptions.defaults()` has experimental behavior disabled. A request
that needs experimental behavior must explicitly opt in with `new JsonOptions(true)`.
Stable typed authoring always emits stable `1.0.0`. Exact Dev validation supports
`0.9.0-alpha`, `1.0.0` and `1.1.0-alpha` separately.

<!-- mxc-example: java DevCapture.java backend -->
```java
package docs;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;

public final class DevCapture {
  private DevCapture() {}

  public static void main(String[] args) throws Exception {
    try (Mxc client = Mxc.create()) {
      var dev = MxcDev.attach(client);
      var exact = ExactRequest.from(Requests.command("/usr/bin/printf mxc-dev"));
      var result = dev.run(exact, JsonOptions.defaults(), CaptureOptions.defaults());
      if (result.outcome().exitCode() != 0 || !result.stdoutUtf8().equals("mxc-dev")) {
        throw new AssertionError("Dev workload failed");
      }
    }
  }
}
```

`ExactRequest.of(text)` keeps the accepted input text, including whitespace.
Equality is exact text equality rather than normalized JSON equality. Requests
reject unknown fields/versions, duplicate keys, leading BOM, malformed UTF-16,
unpaired surrogate escapes, trailing roots and schema violations. The request
budget is 1 MiB of encoded UTF-8, with at most 64 JSON nesting levels and 1024
characters per numeric token. General `JsonValue.parse` accepts up to 4 MiB but
embedding its result in a request still obeys the request limit. Execution strings
reject NUL; schema-permitted annotation/comment values preserve their ordinary
JSON meaning. JSON numbers retain exact decimal value rather than using `double`.

## Diagnostics and telemetry

`MxcException.code()` identifies the stable Java failure category. Native detail
is optional and detached from native buffers; local preflight failures do not
invent native status values. `partialResult()` can retain output from a failed
capture. Public summaries redact command lines, environment values, paths and
payloads; explicitly reading diagnostics is an application decision. Avoid logging
raw exact requests or captured data merely to diagnose a failure.

Linux telemetry/consent reports the upstream non-Windows state. Calling the
consent API does not display a supplied presenter on Linux. A present callback
object is not evidence that the backend uses it. Do not infer a consent grant
from a platform that does not implement that consent flow.

| Symptom | Meaning and action |
| --- | --- |
| `NATIVE_ACCESS_DENIED` | Grant the single permission for the actual classpath or named-module mode. |
| `UNSUPPORTED_PLATFORM` | Check that the candidate includes your OS/CPU runtime and that the host satisfies its dependencies. |
| `UNSUPPORTED_CONTAINMENT` | Check the SDK's supported containment routes for the execution host. |
| `RUNTIME_MISMATCH` / integrity failure | Check that POM, SDK, embedded runtime resources and copied bytes belong to the same accepted candidate. |
| Runtime loading error | Check the native-library requirements in the candidate manifest and the permissions of the private cache. |
| Backend exists but workload fails | Inspect the actual backend prerequisites, host permissions and workload exit or stderr. |
| `OUTPUT_LIMIT` / `DRAIN_TIMEOUT` | Inspect retained partial output and cleanup, then adjust an intentional bounded budget or fix the consumer drain. |
| Close budget expired | Observe the exception's eventual `cleanup()`; no early release or successful-cleanup claim is implied. |

The default runtime cache is SDK-managed and private. An advanced administrator
can provide `ClientOptions.runtimeDirectory` as an already expanded, exact
verified bundle; this is not an arbitrary library path or a way to disable trust
checks. Do not edit manifests, replace native bytes or weaken permissions to
force a load. Unsupported or corrupt matching resources fail before execution
and never trigger a download or fallback to another platform's runtime.
