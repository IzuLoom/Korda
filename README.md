# Korda

Korda brings proven infrastructure engines to Java and Kotlin through independent, strongly typed libraries. Each product has its own Maven packages, so applications can adopt just the capabilities they need.

Korda targets the JVM and GraalVM Native Image. Java defines the public APIs, with Kotlin DSLs where they make a domain easier to express. For native engines, each library makes resource ownership and performance costs explicit so callers know what they allocate, copy and release.

## MXC

**Korda MXC** is the Java binding for Microsoft eXecution Container (MXC), Microsoft's Rust engine for running commands in a sandbox. An application specifies a command and its filesystem and network policy. The engine runs the command under those restrictions. [Microsoft MXC](https://github.com/microsoft/mxc)

The binding connects Java and Kotlin applications to the Rust engine through Java’s Foreign Function & Memory API (FFM) and MXC’s C ABI.

```mermaid
flowchart LR
    app["Java or Kotlin application"] --> binding["Korda MXC"]
    binding -->|"FFM · C ABI"| engine["Microsoft MXC (Rust)"]
```
