# Install and run the single SDK dependency

Use a Java 25 JDK for the native architecture of the execution host.

- On GNU/Linux x86_64, the host must satisfy the selected ELF's CPU, glibc and
  dynamic-library requirements in its manifest.
- On Apple Silicon, the loader verifies the dylib and the macOS deployment
  version in its manifest. Seatbelt process containment requires macOS 15 or later.
- On Windows x64, the loader selects the bundled AMD64 PE32+ DLL and verifies
  its digest. An execution backend also needs the Windows features and
  permissions reported for that host.

All platforms use the same Maven coordinate. The combined candidate embeds
one bundle per supported host. Local qualification builds use the corresponding
single-runtime cohort. Identify the tested candidate by its main JAR SHA-256
and install different builds in separate local repositories.
Jackson Core 3.3.0 and JSpecify 1.0.0 are ordinary transitive Java dependencies.
Do not omit those dependencies when constructing a classpath or module path.
Kotlin applications use their ordinary language runtime; the SDK itself does not
depend on Kotlin or coroutines.

## Independent Maven project

Create an application directory and save this as `pom.xml`. The default version
below is a proposal; pass `-Dmxc.version=YOUR_ACCEPTED_CANDIDATE` for locally
installed candidates. A normal published artifact, when authorized and available,
will resolve without the SDK source repository, root reactor or private parent.

<!-- mxc-example: xml pom.xml project -->
```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>example</groupId>
  <artifactId>mxc-application</artifactId>
  <version>1</version>
  <properties>
    <mxc.version>0.2.0</mxc.version>
    <maven.compiler.release>25</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencies>
    <dependency>
      <groupId>io.github.izuloom.korda</groupId>
      <artifactId>mxc</artifactId>
      <version>${mxc.version}</version>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.16.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-resources-plugin</artifactId>
        <version>3.5.0</version>
      </plugin>
      <plugin>
        <groupId>org.graalvm.buildtools</groupId>
        <artifactId>native-maven-plugin</artifactId>
        <version>1.1.20</version>
        <configuration>
          <mainClass>docs.InspectRuntime</mainClass>
          <imageName>inspect-runtime</imageName>
          <buildArgs>
            <buildArg>-O2</buildArg>
            <buildArg>-march=compatibility</buildArg>
            <buildArg>--enable-native-access=ALL-UNNAMED</buildArg>
          </buildArgs>
        </configuration>
      </plugin>
    </plugins>
  </build>
</project>
```

Save this application as `src/main/java/docs/InspectRuntime.java`. It verifies
and loads the actual bundled runtime and queries diagnostics. It does not launch
a sandboxed workload or prove an available backend can execute one.

<!-- mxc-example: java InspectRuntime.java runtime -->
```java
package docs;

import io.github.izuloom.korda.mxc.Mxc;

public final class InspectRuntime {
  private InspectRuntime() {}

  public static void main(String[] args) {
    try (Mxc client = Mxc.create()) {
      var runtime = client.runtimeInfo();
      System.out.println(runtime.sdkVersion() + " " + runtime.nativeVersion()
          + " " + runtime.runtimeId());
      System.out.println(client.platformSupport());
      System.out.println(client.availableBackends());
    }
  }
}
```

Build using Maven 3.10.2 and resolve the normal transitive dependencies:

<!-- mxc-command: classpath -->
```bash
mvn -Dmxc.version="$MXC_VERSION" compile
mvn -Dmxc.version="$MXC_VERSION" org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath -Dmdep.outputFile=classpath.txt
java --enable-native-access=ALL-UNNAMED -cp "target/classes:$(cat classpath.txt)" docs.InspectRuntime
```

`MXC_VERSION` is your selected, actually available candidate/release version. The
application owns `main`. The SDK is a library and has no `Main-Class` manifest;
launch the application class as above.

## Named modules

For a JPMS application add the descriptor below to `src/main/java/module-info.java`.
The Stable and Dev APIs share the one SDK module. Internal packages are not exported.

<!-- mxc-example: java module-info.java module -->
```java
module example.mxc {
  requires io.github.izuloom.korda.mxc;
}
```

Recompile, then grant native access to the SDK module that calls the native API:

<!-- mxc-command: jpms -->
```bash
mvn -Dmxc.version="$MXC_VERSION" compile
java --enable-native-access=io.github.izuloom.korda.mxc --module-path "target/classes:$(cat classpath.txt)" -m example.mxc/docs.InspectRuntime
```

Use exactly the permission appropriate for the packaging mode. Combining an
unresolved named module with classpath Native Image configuration is not portable.
No `--add-opens`, JNI registration or private JDK access is needed.

## Native Image

The tested toolchain is GraalVM Community `25.6.5.1+2.1`, based on Java
`25.0.5.1`. With the classpath project, the pinned application plugin builds and
runs the executable using SDK-owned metadata automatically:

<!-- mxc-command: native-maven -->
```bash
mvn -Dmxc.version="$MXC_VERSION" compile org.graalvm.buildtools:native-maven-plugin:1.1.20:compile-no-fork
./target/inspect-runtime
```

For a named-module application use the same resolved JARs and the module-specific
permission when invoking Native Image:

<!-- mxc-command: native-jpms -->
```bash
native-image -O2 -march=compatibility --enable-native-access=io.github.izuloom.korda.mxc --module-path "target/classes:$(cat classpath.txt)" -m example.mxc/docs.InspectRuntime inspect-runtime
./inspect-runtime
```

The executable loads the verified shared library at runtime and needs the
selected backend’s host prerequisites. Native Image embeds every resource
tree in the candidate and extracts only the current target. The SDK supplies FFM
descriptors, static callback registration, runtime initialization and resource
metadata. Applications do not write those configuration files or run a tracing
agent. Portable acceptance uses `-march=compatibility`; a stronger CPU target is
an application deployment choice that needs matching-host testing.

### Windows PowerShell

Use the same Maven project and candidate version. Set `$env:MXC_VERSION` to
the selected version and use Windows path-list separators.

```powershell
mvn.cmd "-Dmxc.version=$env:MXC_VERSION" compile
mvn.cmd "-Dmxc.version=$env:MXC_VERSION" org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath "-Dmdep.outputFile=classpath.txt"
$dependencies = (Get-Content -Raw classpath.txt).Trim()
$applicationPath = "target/classes;$dependencies"
java --enable-native-access=ALL-UNNAMED -cp $applicationPath docs.InspectRuntime
```

For the named-module variant, add the module descriptor above and recompile.

```powershell
java --enable-native-access=io.github.izuloom.korda.mxc --module-path $applicationPath -m example.mxc/docs.InspectRuntime
```

Build an image from the x64 Visual Studio developer environment with MSVC
and the Windows SDK installed. The classpath Maven goal above produces
`target/inspect-runtime.exe`. With the named-module project, build and run the
following from the same environment.

```powershell
native-image.cmd -O2 -march=compatibility --enable-native-access=io.github.izuloom.korda.mxc --module-path $applicationPath -m example.mxc/docs.InspectRuntime inspect-runtime
.\inspect-runtime.exe
```

## Kotlin

Kotlin 2.5.0 targets JVM 25 and reads the SDK's JSpecify nullability. Java records
use their Java accessor methods. Kotlin's `use` scopes the owned `Mxc` client.
This example performs value construction only and needs no native-access flag.
For an example calling `Mxc.create()`, use the same classpath/native-access setup
as Java and include the application's Kotlin standard library normally.

<!-- mxc-example: kotlin KotlinValues.kt pure -->
```kotlin
package docs

import io.github.izuloom.korda.mxc.config.ContainerRequest
import io.github.izuloom.korda.mxc.config.Environment
import io.github.izuloom.korda.mxc.config.EnvironmentEntry

fun main() {
    val request = ContainerRequest.builder("/usr/bin/printf mxc-example")
        .environment(Environment.replace(listOf(EnvironmentEntry("LANG", "C"))))
        .build()
    check(request.contractVersion() == "1.0.0")
    println(request.toJson())
}
```

Java's compiler does not enforce JSpecify by itself. Invalid null inputs still
throw `NullPointerException` before native acquisition. Kotlin's strict JSpecify
analysis additionally rejects those call sites during compilation.
