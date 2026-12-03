# Contributing to Korda

Start a topic branch from `mxc` and open your pull request against `mxc`. Keep changes to a product in its directory under `modules/`. Use English for documentation, code comments, CI messages, and pull request titles and descriptions.

## Build and test

Use JDK 25 and the checked-in Maven Wrapper. From the repository root, verify the example and run its packaged entry point. On Windows, use `mvnw.cmd` in place of `./mvnw`.

```sh
./mvnw -f modules/mxc/pom.xml verify
java -jar modules/mxc/target/mxc-0.1.0.jar
```

On macOS with Homebrew, install the same JDK distributions used in CI and verify the native executable locally.

```sh
brew install --cask temurin@25 graalvm-jdk@25
/Library/Java/JavaVirtualMachines/graalvm-25.jdk/Contents/Home/bin/native-image \
  --no-fallback -jar modules/mxc/target/mxc-0.1.0.jar -o modules/mxc/target/mxc
modules/mxc/target/mxc
```

Run `./mvnw verify` to build all registered modules. For changes to CI module selection, run the planner tests with Python 3. If you use pre-commit, `pre-commit install` also runs these tests when planner files change.

```sh
python3 -m unittest discover -s scripts/ci -p 'test_*.py'
```

## Propose a change

Describe the observable behavior and how you tested it. Update the Javadoc, tests and consumer example when changing a public API. For FFM code, document which side owns the memory or handle, when it can be released and how native errors reach the caller. Include platform and measurement details for performance claims.

Maintainers review module versions before promoting `mxc` to `main` in a separate pull request. Merging that promotion can publish newly added or versioned Maven artifacts. The module planner and release checks are described in [AGENTS.md](AGENTS.md).
