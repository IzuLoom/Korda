# Contributing to Korda

Start MXC topic branches from `mxc` and open your integration PR against `mxc`. Each Maven package lives in `modules/<artifactId>/`. The root reactor lists packages and the [product catalog](products.json) groups them for publication. Use English for documentation, code comments, CI messages and pull requests.

## Select checks in the PR title

Choose the scopes that describe the work you want reviewed. Put them together at the start of the title, followed by a space and the summary.

- `[ci] Simplify workflow validation`
- `[mxc][mxc-tests] Fix process shutdown`
- `[mxc-native][mxc-aot] Adapt the FFI descriptors`
- `[mxc-all] Promote MXC to main`

The [catalog](.github/ci/scopes.json) defines the complete set. Every PR uses this convention regardless of its branches. Editing a title triggers CI again. Invalid or missing prefixes fail before product work starts. Repeated scopes and overlapping checks run once per host. Text after the summary starts has no effect on selection.

| Scope | Fixed coverage |
| --- | --- |
| `[ci]`, `[mxc-ci]` | Workflow lint, title and gate contracts, tooling and release control self-tests. No SDK build. |
| `[doc]` | Local Markdown link checks. |
| `[build]` | Maven foundation and toolchain contracts on Linux, macOS and Windows. |
| `[mxc]` | Foundation, schema, loader and API checks on all three hosts, plus the Linux SDK behavior checks. |
| `[mxc-tests]` | JVM, Linux backend and security integration, plus macOS and Windows package behavior checks. |
| `[mxc-native]` | Native producers and ABI checks on each host. |
| `[mxc-aot]` | Linux Native Image conformance and the macOS and Windows installed package probes, including Native Image. |
| `[mxc-package]` | Java and Kotlin consumers, package inventory and installed package checks on each host, plus Linux compatibility. |
| `[mxc-doc]` | Executable MXC consumer documentation on Linux. Use `[doc]` for links alone. |
| `[mxc-perf]` | Linux performance and retention measurements. Allow several hours. |
| `[mxc-release]`, `[release]` | One versioned three-platform Maven product, matching-host consumers, AOT and disposable-key signing. No Central upload. |
| `[mxc-all]` | All MXC integration suites, including CI controls, benchmarks and release rehearsal. |
| `[all]` | All registered products and shared checks, including Markdown. |

Only `[mxc-perf]`, `[mxc-all]` and `[all]` run benchmarks. Each suite includes its own build prerequisites. The two formal review and release acceptance commands require separate recorded evidence and remain explicit operations. See the [rehearsal guide](docs/releases/README.md).

## Validate the change

Describe observable behavior and list the checks you ran. Include platform and measurement details for performance claims. Update Javadoc, tests and consumer examples with public API changes. For FFM code, document memory ownership, handle lifetime and how native errors reach callers.

For changes to CI, run the small control checks from the repository root. The task runner test uses PowerShell 7 (`pwsh`). Hosted CI also runs actionlint and validates release tooling.

```sh
node --test .github/ci/*.test.mjs
node .github/ci/docs.mjs
python3 -m unittest discover -s eng/build/tests -v
python3 -m unittest discover -s eng/release -v
```

For an SDK change use a supported native host and the [pinned toolchains](eng/build/toolchains.md). With the required tools and MXC source available, build a host package and run an individual task.

```sh
python3 eng/package/build.py
./mvnw verify
python3 eng/build/check_task.py mxc-packaging
```

On Windows x64 use the Visual Studio x64 developer environment with MSVC and the Windows SDK. Use `python` and `.\\mvnw.cmd` in PowerShell. On Apple silicon use Xcode Command Line Tools. Native Image probes use GraalVM for JDK 25. See [consumer installation](docs/consumers/installation.md) for classpath and JPMS usage.

## Review and promote

The PR author selects the suites. Reviewers check that the title covers the change. Dependency review and secret scanning remain part of PR security. CodeQL runs without a product build for scopes other than Markdown alone.

`CI / Verification` uses the current Actions `needs` results. Selected workflows must succeed and unselected workflows must be skipped. The merge queue runs CI self-checks and security on its combined commit. A branch push after merging does not repeat the PR jobs.

After integration, open a separate `[mxc-all]` promotion PR from `mxc` to `main`. Only the [release procedure](docs/releasing.md) on `main` can publish. A PR scope cannot request a production signature or create a release tag.
