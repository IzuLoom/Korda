# Korda

Korda is a family of modular, high-performance infrastructure libraries for Java and Kotlin. Applications choose the Maven packages they need. Each product has its own release schedule, and its packages share one version.

Java is the implementation language and defines the strongly typed public APIs. Kotlin DSLs can express operations in the vocabulary of a particular domain. When a mature implementation already exists in C++, Go, Rust or another language, a product can expose a C ABI and call it through Java's Foreign Function & Memory API (FFM). Qt/QML is one possible application of this approach. Each product documents its performance characteristics, resource ownership and supported platforms, and is designed for both the JVM and GraalVM Native Image.

## Run the first product

`mxc` is a small Java library with a command-line entry point. The same JAR exposes a public greeting method and runs as a Hello World program. It has no runtime dependencies.

With JDK 25 installed, build and run it from the repository root. On Windows, use `mvnw.cmd` in place of `./mvnw`.

```sh
./mvnw -f modules/mxc/pom.xml verify
java -jar modules/mxc/target/mxc-0-SNAPSHOT.jar
```

Expected output is `Hello, World!`.

## Use it in an application

The first planned release is `io.github.izuloom.korda:mxc:0.1.0`. Once `mxc/v0.1.0` is published, add this dependency to your application. To try the development build now, run `./mvnw -f modules/mxc/pom.xml install` and use `0-SNAPSHOT` as the dependency version.

```xml
<dependency>
  <groupId>io.github.izuloom.korda</groupId>
  <artifactId>mxc</artifactId>
  <version>0.1.0</version>
</dependency>
```

```java
import io.github.izuloom.korda.mxc.HelloWorld;

class Example {
    public static void main(String[] args) {
        System.out.println(HelloWorld.greeting());
    }
}
```

## Development

MXC changes go through a pull request into `mxc` and a separate promotion pull request into `main`. Merges run validation. To publish the first version, a maintainer runs **Release Product** from `main`, selects `mxc` and enters `0.1.0`. Pushing the annotated tag `mxc/v0.1.0` on reviewed `main` history is the command-line alternative. CI verifies the public Maven artifacts before creating the GitHub Release with MXC's changelog.

Implementation and tests live together under [modules/mxc](modules/mxc). See the [contribution guide](CONTRIBUTING.md), [module and CI instructions](AGENTS.md), [release guide](docs/releasing.md) and [security policy](SECURITY.md). Project designs and plans have their own repositories. [Korda-Design](https://github.com/IzuLoom/Korda-Design) · [Korda-Plan](https://github.com/IzuLoom/Korda-Plan)

Korda is distributed under the [MIT license](LICENSE). Build-tool notices are listed in [third-party notices](THIRD_PARTY_NOTICES.md).
