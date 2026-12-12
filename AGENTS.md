# Repository guidelines

Use English for documentation, comments, CI messages and PRs. Target MXC integration PRs at `mxc`. Review promotion to `main` in a separate PR titled `[mxc-all] Promote MXC to main`. Run the relevant checks locally. For Maven product changes prepare the SDK and run `./mvnw verify`.

## CI

- Choose coverage before opening a PR. Start the title with one or more adjacent lowercase scopes followed by a space and an English summary, for example `[mxc][mxc-tests] Fix process shutdown`. The title alone selects work on every source and target branch. Correct the title to change the selection.
- Use `[ci]` for shared workflows, `[mxc-ci]` for MXC workflow checks, `[doc]` for Markdown, `[build]` for the shared Maven foundation and `[release]` for a release rehearsal.
- Use `[mxc]` for SDK development. Add `[mxc-tests]` for integration, `[mxc-native]` for native and ABI work, `[mxc-aot]` for Native Image, `[mxc-package]` for consumers and packaging, `[mxc-doc]` for executable consumer documentation, `[mxc-perf]` for benchmarks and `[mxc-release]` for a three-host rehearsal. Reserve `[mxc-all]` for full MXC integration and `[all]` for all products.
- Consult the [scope catalog](.github/ci/scopes.json) and [contributor guide](CONTRIBUTING.md). Add new scopes with tests, update the full suites, and document them here. Run `node --test .github/ci/title.test.mjs` for CI changes. Do not infer suites from paths, branch names, labels or PR descriptions.
- Run independent build steps and tests in parallel, including within a package and across operating systems. Start a consumer after its producer succeeds. Give parallel checks separate writable outputs and run platform behavior on a matching host.
- Build each candidate once per runtime set. JVM and Native Image consumers verify the same frozen Maven artifacts before use.
- `CI / Verification` is the sole required check. It checks native Actions results for this run. Every selected job must succeed. Merge groups run CI self-checks and the security baseline. Branch pushes do not repeat PR checks.

## Releases

- Register each module in the Maven reactor and assign it to one product in `products.json`. Refresh the product selector with `python3 eng/release/sync_product_choices.py`.
- Release rehearsal CI stamps the version once, builds the three native runtimes on matching hosts, and assembles one Maven JAR. Consumers on all three hosts must verify the same Maven artifacts before signing.
- Run **Release Product** on `main`, or push an annotated `<product>/vX.Y.Z` tag on its history. The tag sets the version for every package in that product.
- CI tests, signs and publishes the packages to Maven Central. It verifies the public artifacts before creating the GitHub Release. [Release guide](docs/releasing.md)
