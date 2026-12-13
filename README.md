# Korda

Korda brings proven infrastructure engines to Java and Kotlin through independent, strongly typed libraries. Each product has its own Maven packages, so applications can adopt just the capabilities they need.

Korda targets the JVM and GraalVM Native Image. Java defines the public APIs, with Kotlin DSLs where they make a domain easier to express. For native engines, each library makes resource ownership and performance costs explicit so callers know what they allocate, copy and release.

## MXC

[Microsoft eXecution Container (MXC)](https://github.com/microsoft/mxc) is a Rust engine that runs commands in a sandbox with configurable filesystem and network access.

Korda MXC is its Java binding for GNU/Linux x86_64, Apple Silicon macOS and
Windows x64. See the [consumer guides](docs/consumers/README.md) for the Maven
dependency and Java 25 and Native Image setup.
