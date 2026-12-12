# MXC build foundation

The product is the parent-free `modules/mxc/pom.xml` and JPMS module
`io.github.izuloom.korda.mxc`. The root POM is a private aggregate reactor whose
install and deploy actions are skipped. Development versions remain
`0-SNAPSHOT`.

## Fixed inputs

The implementation inputs are Plan
`8e85b9db26627b55f848b61522680a04bfce6f79` (MXC-FOUNDATION) and Design
`302002758edd3a49a0dff7180820f0382f74d96f`: C01 revision 2, C06 revision 3 and
C07 revision 2. The upstream engine is Microsoft MXC `v1.1.0` at
`c66201839d63cae2239db5e92f1f1d6076cf5181`; this foundation does not build or
execute that engine.

| Input | Required version or setting |
| --- | --- |
| Java | JDK 25, including `java`, `javac`, `jar` and `javap`; compiler release 25 |
| GraalVM for later AOT acceptance | Community `25.6.5.1+2.1`, JDK `25.0.5.1+2-jvmci-25.6-b29` |
| Kotlin for independent later consumers | 2.5.0; no Kotlin product dependency |
| Maven / Wrapper | 3.10.2 / 3.3.4 `only-script`; retain the checked-in scripts |
| Maven ZIP SHA-256 | `7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df` |
| Product compile dependencies | Jackson Core 3.3.0, JSpecify 1.0.0 |
| JVM tests | JUnit BOM 6.1.3; Jupiter and Platform launcher are test-scoped |
| Compiler / resources / JAR / install | 3.16.0 / 3.5.0 / 3.5.1 / 3.2.0 |
| Surefire / Failsafe | 3.5.4 / 3.5.4 |
| Source / Javadoc / Toolchains / Clean | 3.4.0 / 3.12.0 / 3.3.0 / 3.5.0 |
| Existing release profile | GPG 3.2.8; Central plugin 0.12.0 with upload disabled |
| Generated-source registration | Build Helper 3.6.1, standard `add-source` goal |
| Foundation inspection tools | Maven Help 3.5.1 and Dependency 3.9.0, explicit goal invocations only |

Set `JAVA_HOME` to the intended JDK and put its `bin` on `PATH`. The Maven
Toolchains selection uses `[25,26)` and reuses the selected running JDK when it
matches; the acceptance driver additionally rejects a launcher of another major.
Use Python 3.12 or later. On Linux and macOS, install `unzip` and the Maven
Wrapper's download prerequisites so the wrapper uses the pinned ZIP. On Windows
x64, use the checked-in `mvnw.cmd` and run native builds and Native Image from
an x64 Visual Studio developer environment including MSVC and the Windows SDK.
Keep toolchain archives, host-specific paths and credentials local.

## Bootstrap acceptance

From the repository root run:

```bash
python3 eng/build/check.py
```

On Windows, run `python eng/build/check.py` in PowerShell.

The driver performs these cases and returns nonzero on failure. An unavailable
host/tool prerequisite returns exit 2 with `BLOCKED`; a failed command or
assertion returns exit 1 with `FAILED`.

| Case | Observable assertion |
| --- | --- |
| F01 | The selected Java launcher and compiler are version 25 |
| F02 | The retained wrapper uses the fixed Central URL/checksum and runs Maven 3.10.2 on Java 25 |
| F03 | One parent-free product, unpublished reactor, exact dependency scopes, no Hello entrypoint/Main-Class and safe default lifecycle |
| F04 | Four disjoint generated Java roots, unfiltered runtime resources, and source exclusions for runtime/AOT metadata |
| F05 | Real root/direct Maven `validate`, generated-source registration, independent effective POMs and actual resolution of only the two production dependencies |
| F06 | The actual descriptor fails compilation when exported packages contain only `package-info.java` |
| F07 | The copied descriptor compiles with three package-private anchors; its compiled exports/requires exactly match C01/C06 |
| F08 | An independent consumer cannot access the unexported internal SPI; the actual product JAR plugin configuration emits no Main-Class |

For the wrong-JDK regression, select an installed Java 21 or 24 JDK and run
`python3 eng/build/check.py --toolchain-only`. It must return nonzero before
Maven runs. The same command with JDK 25 must succeed. The complete bootstrap
command above remains the acceptance entrypoint.

All descriptors, fixture anchors, effective POMs, resolved dependencies and the
explicitly named `foundation-descriptor-fixture` JAR stay under root
`target/foundation-jpms/`. The fixture uses the final product descriptor and its
real external dependencies. It reuses the product JAR plugin configuration but
never runs `install`, `deploy`, signing or publication. It is not an SDK artifact.
No anchor is added to `modules/mxc/src/`.

`MXC_MAVEN_ARGS` may supply ordinary invocation-specific Maven arguments, for
example `--settings /temporary/settings.xml` or a task-local
`-Dmaven.repo.local=/temporary/cache`. The Python build tools parse it into
arguments. On Windows, backslashes are literal. Quote arguments containing
spaces with single or double quotes. A restricted environment may need a
temporary Maven proxy settings file and its existing Java trust store. Diagnose
DNS, download and certificate errors,
fix the invocation, then retry; do not reinterpret them as successful skipped
validation. Keep credentials out of command logs and repository files.

The explicit task entry point invokes the same foundation driver.

```bash
python3 eng/build/check_task.py mxc-foundation
```

## Generation and integration boundary

The product POM registers these source directories in `generate-sources`:

- `target/generated-sources/mxc-ffi`
- `target/generated-sources/mxc-schema`
- `target/generated-sources/mxc-schema-dev`
- `target/generated-sources/runtime`

It copies `target/generated-resources/runtime` and maintained main resources
without filtering. ABI, Schema, native-build and loader owners supply their real
producers. Their orchestration must finalize the selected native bundles and manifests,
hash the manifests, generate runtime expectations and copy the verified resource
trees **before** Java compilation. Registering roots does not claim those inputs
already exist or run placeholder generators. There is one product module and no
Maven artifact cycle.

The existing version-stamping adapter may stamp a chosen candidate only in a
disposable checkout, before manifest hashes and trust constants are generated.
Every runtime `sdkVersion` must then use the effective product POM version. The
catalog identifier `0.2.0-design` is never a runtime or release version. Complete
cohort checks belong to native-build, loader, packaging and release acceptance.

Full `./mvnw verify`, source/Javadoc attachment inspection and independent
classpath/JPMS consumers require real API/Schema/Dev classes. The final descriptor
intentionally exports their packages before those owners materialize them; the
bootstrap does not weaken exports or install dummy classes to make an incomplete
SDK build green. JVM engine execution, Native Image and backend acceptance remain
separate gates and cannot be satisfied by F01–F08.

The product accepts x86_64 Linux hosts satisfying the produced GNU binary
and backend prerequisites. Ubuntu 24.04 remains an example CI runner, not a
distribution-name or additional minimum-image gate (user clarification,
2026-12-04; Design C06 revision 4/C07 revision 3). Record actual distribution,
kernel, CPU, libc, OpenSSL and measured ELF symbol requirements. The macOS
arm64 and Windows x64 lanes each exercise their own platform-native binary.
A combined publication candidate requires execution against the same main
JAR on all supported hosts. Bubblewrap/LXC require
their actual tools, services, namespace and security permissions. Missing
capabilities remain blocked and never trigger host security changes or
unsandboxed fallback execution.
