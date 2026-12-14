# Korda

Independent libraries for Java and Kotlin applications on the JVM and GraalVM Native Image.

| Module | Purpose |
| --- | --- |
| [MXC](modules/mxc) | Java bindings for [Microsoft eXecution Container](https://github.com/microsoft/mxc) on Linux x64, macOS arm64 and Windows x64. |

Open the repository root in IntelliJ IDEA with the Gradle wrapper and a JDK 21 or newer. Run `build` for the current host. Gradle manages the Java 25 toolchain, Rust and binding generators. The generated Javadoc describes the public API.

Native builds require Git, tar and the host C toolchain. Use Visual Studio C++ x64 Build Tools with the Windows SDK, Xcode Command Line Tools on macOS, or a Linux compiler with binutils, pkg-config, OpenSSL and zlib development headers.

Run `:mxc:performanceTest` with the Gradle wrapper and GraalVM Native Image on Linux x64, macOS arm64 or Windows x64. Start the PR title with `[mxc-perf-linux]`, `[mxc-perf-macos]` or `[mxc-perf-windows]` to select one host. `[mxc-perf]` runs all three jobs in parallel.

On macOS, the C, JVM and Native Image clients use Seatbelt and share the Linux workload sizes and sample counts, including all six PTY cases. To avoid stalls during concurrent Seatbelt launches, each client starts the processes in a group one at a time and includes that cost in the measurement. All readers and handles must be ready before the transfers start together.

Only the macOS performance launcher uses `-march=native` so its timed SHA-256 checks can use the host CPU's SHA-2 instructions. The report records this setting for baseline comparisons. Find the results in `modules/mxc/build/reports/performance/seatbelt/summary.json` or the `mxc-performance-macos` CI artifact.

Windows shares the Linux workload sizes and sample counts for all non-PTY cases. Hosted Windows runners without ProcessContainer verify the native, JVM and Native Image errors and run independent FFM and lifetime checks. Their reports mark the backend unavailable and omit container timings.
