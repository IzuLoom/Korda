# Contributing to Korda

Start a topic branch from `mxc` and open your MXC pull request against `mxc`. Each Maven package lives in `modules/<artifactId>/`. The root reactor lists the packages, and the [product catalog](products.json) groups them into independently released products. Use English for documentation, code comments, CI messages, and pull request titles and descriptions.

## Build and test

Use JDK 25 and the checked-in Maven Wrapper. From the repository root, verify the example and run its packaged entry point. On Windows, use `mvnw.cmd` in place of `./mvnw`.

```sh
./mvnw -f modules/mxc/pom.xml verify
java -jar modules/mxc/target/mxc-0-SNAPSHOT.jar
```

On macOS with Homebrew, install the same JDK distributions used in CI and verify the native executable locally.

```sh
brew install --cask temurin@25 graalvm-jdk@25
/Library/Java/JavaVirtualMachines/graalvm-25.jdk/Contents/Home/bin/native-image \
  --no-fallback -jar modules/mxc/target/mxc-0-SNAPSHOT.jar -o modules/mxc/target/mxc
modules/mxc/target/mxc
```

Run `./mvnw verify` to build all registered modules. For changes to CI module selection, run the planner tests with Python 3. If you use pre-commit, `pre-commit install` also runs these tests when planner files change.

```sh
python3 -m unittest discover -s scripts/ci -p 'test_*.py'
```

## Propose a change

Describe the observable behavior and how you tested it. Update the Javadoc, tests and consumer example when changing a public API. For FFM code, document which side owns the memory or handle, when it can be released and how native errors reach the caller. Include platform and measurement details for performance claims.

After the change lands on `mxc`, a maintainer reviews the `mxc` → `main` promotion in a separate pull request. Both merges run ordinary CI with the development version `0-SNAPSHOT`. To publish a reviewed product, use **Actions → Release Product** on `main` and select its name and version. Its registered packages ship together. See the [CI guide](AGENTS.md) and [release procedure](docs/releasing.md).

### Required merge check

Korda repositories use **CI / Verification** as the single required GitHub Actions check on integration and default branches. It runs for every pull request and merge group. Pushes, schedules and manual runs report **Branch verification** under a separate name.

The gate compares the diff plan with the actual jobs from that workflow run. Documentation-only PRs still require planning, dependency review and secret scanning. Affected modules also require their builds, product rehearsals and language scans. On scanned PRs, the gate waits for GitHub's separate CodeQL verdict. A required result must be present and successful. Only skips authorized by the plan are accepted.
