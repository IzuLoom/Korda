# Korda MXC for Java and Kotlin

Korda exposes Microsoft MXC through Java 25 on GNU/Linux x86_64, Apple Silicon
macOS and Windows x64. An application uses one product dependency,
`io.github.izuloom.korda:mxc`. The same JAR provides the Stable API, explicitly
selected Dev API and Native Image configuration. The combined candidate contains
`linux-x86_64`, `macos-aarch64` and `windows-x86_64`. The SDK selects and verifies
the runtime for the current OS and CPU.

**Release status:** `0.2.0` is the proposed first complete SDK, not a published
release announcement. Build or obtain an accepted candidate before trying these
instructions. The immutable `0.1.0` artifact contains only the Hello bootstrap.
It has no native MXC engine. The complete SDK intentionally removes
`HelloWorld.greeting()` and `HelloWorld.main(String[])`, a breaking 0.x migration.
Applications migrating from that example provide their own main class and use
`Mxc`. Existing `0.1.0` bytes and tags remain unchanged.

## Guides

- [Installation, JVM and Native Image](installation.md): one dependency, Java
  prerequisites, native-access permission and classpath/module-path commands.
- [Execution, IO, cancellation and PTY](execution.md): typed requests, ownership,
  bounded capture, concurrent drains and eventual cleanup.
- [Security, Dev and troubleshooting](security-and-dev.md): backend prerequisites,
  explicit policy, exact Dev requests, errors and platform scope.

The maintained examples are complete applications. Their compilation is checked
against the installed candidate JAR, including Java classpath, Java JPMS and
Kotlin 2.5.0. Runtime examples additionally require the indicated native/backend
gate. A blocked backend does not turn an example into successful execution
evidence; consult the candidate's test results for the actual CPU and host.

These guides describe the reviewed SDK contract. Sources and Javadoc are standard
attachments to the same Maven coordinate. They document every public declaration,
including defaults, nullability, ownership and failure behavior.
