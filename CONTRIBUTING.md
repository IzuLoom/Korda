# Contributing to Korda

Start a topic branch from `mxc` and open your MXC pull request against `mxc`. Each Maven package lives in `modules/<artifactId>/`. The root reactor lists the packages, and the [product catalog](products.json) groups them into independently released products. Use English for documentation, code comments, CI messages, and pull request titles and descriptions.

## Build and test

Build and verify the Linux MXC SDK from the repository root with Python 3 and the [pinned toolchains](eng/build/toolchains.md). The packaging check prepares the build inputs, builds the product with the Maven Wrapper, and exercises independent JVM and Native Image consumers.

```sh
python3 eng/ci/run.py --check mxc-packaging --prepare
./mvnw verify
```

The [consumer installation guide](docs/consumers/installation.md) shows how to run an application against the built SDK on the classpath and module path. On Apple silicon, run the Darwin native checks and the Maven consumers against one local macOS candidate. Use Python 3.12+, Xcode Command Line Tools and GraalVM for JDK 25. The native producer runs first. Java, Kotlin and classpath/JPMS Native Image consumers use the same installed coordinate and JAR digest.

```sh
python3 eng/ci/run.py --machine macos-aarch64 --prepare \
  --check mxc-native-build --check mxc-consumers --check mxc-packaging
```

On Windows x64, use Python 3.12+, the x64 Visual Studio developer environment
with MSVC and the Windows SDK, and GraalVM Community for JDK 25. Run the native
producer, C ABI, loader and independent consumers in the matching Windows lane.

```powershell
python eng/ci/run.py --machine windows-x86_64 --prepare `
  --check mxc-native-build --check mxc-abi-generator --check mxc-loader `
  --check mxc-consumers --check mxc-packaging
.\mvnw.cmd verify
```

The macOS and Windows packaging checks exercise Native Image resources and C
calls from classpath and JPMS images. The Linux `mxc-aot` conformance driver also
exercises the Linux backend suites. To reproduce a GitHub matrix job locally,
list the jobs with `python eng/ci/run.py --event pull_request --base origin/mxc --list`,
then supply its `--job` ID and `--prepare` on the matching host.

For changes to package selection or CI, run the registered CI self-tests.

```sh
python3 eng/ci/run.py --check mxc-ci
```

## Propose a change

Describe the observable behavior and how you tested it. Update the Javadoc, tests and consumer example when changing a public API. For FFM code, document which side owns the memory or handle, when it can be released and how native errors reach the caller. Include platform and measurement details for performance claims.

After the change lands on `mxc`, a maintainer reviews the `mxc` → `main` promotion in a separate pull request. Both merges run ordinary CI with the development version `0-SNAPSHOT`. To publish a reviewed product, use **Actions → Release Product** on `main` and select its name and version. Its registered packages ship together. See the [CI guide](AGENTS.md) and [release procedure](docs/releasing.md).

### Required merge check

Korda repositories use **CI / Verification** as the single required GitHub Actions check on integration and default branches. It runs for every pull request and merge group. Pushes, schedules and manual runs report **Branch verification** under a separate name.

The gate compares the diff plan with the actual jobs from that workflow run. Documentation-only PRs still require planning, dependency review and secret scanning. Affected modules also require their builds, product rehearsals and language scans. On scanned PRs, the gate waits for GitHub's separate CodeQL verdict. A required result must be present and successful. Only skips authorized by the plan are accepted.
