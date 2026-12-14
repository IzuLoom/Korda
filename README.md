# Korda

Independent libraries for Java and Kotlin applications on the JVM and GraalVM Native Image.

| Module | Purpose |
| --- | --- |
| [MXC](modules/mxc) | Java bindings for [Microsoft eXecution Container](https://github.com/microsoft/mxc) on Linux x64, macOS arm64 and Windows x64. |

Open the repository root in IntelliJ IDEA with the Gradle wrapper and a JDK 21 or newer. Run `build` for the current host. Gradle manages the Java 25 toolchain, Rust and binding generators. The generated Javadoc describes the public API.

Native builds require Git, tar and the host C toolchain. Use Visual Studio C++ x64 Build Tools with the Windows SDK, Xcode Command Line Tools on macOS, or a Linux compiler with binutils, pkg-config, OpenSSL and zlib development headers.

Run `:mxc:performanceTest` with the Gradle wrapper and GraalVM Native Image on Linux or Windows x64. Windows shares the Linux workload sizes and sample counts for all non-PTY cases. PR scopes `[mxc-perf-windows]` and `[mxc-perf-linux]` select one host each. `[mxc-perf]` runs both jobs in parallel. Hosted Windows runners without ProcessContainer verify the native, JVM and Native Image errors and run independent FFM and lifetime checks. Their reports mark the backend unavailable and omit container timings.
