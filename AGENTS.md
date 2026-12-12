# Repository guidelines

Use English for documentation, comments, CI messages and PRs. Target MXC integration PRs at `mxc`. Review product integration and promotion to `main` in separate PRs. Run `./mvnw verify` locally.

## CI

- The Git diff selects changed modules and affected dependents. Shared build changes select all modules. Documentation-only changes skip product builds.
- Run independent build steps and tests in parallel, including within a package and across operating systems. Start a consumer after its producer succeeds. Give parallel checks separate writable outputs and run platform behavior on a matching host.
- Build each candidate once per runtime set. JVM and Native Image consumers verify the same frozen Maven artifacts before use.
- `CI / Verification` always runs on PRs and merge queues. It is the sole required check. Every planned job must succeed, and only planned skips are allowed.

## Releases

- Register each module in the Maven reactor and assign it to one product in `products.json`. Refresh the product selector with `python3 scripts/ci/sync_product_choices.py`.
- Release rehearsal CI stamps the version once, builds the three native runtimes on matching hosts, and assembles one Maven JAR. Consumers on all three hosts must verify the same Maven artifacts before signing.
- Run **Release Product** on `main`, or push an annotated `<product>/vX.Y.Z` tag on its history. The tag sets the version for every package in that product.
- CI tests, signs and publishes the packages to Maven Central. It verifies the public artifacts before creating the GitHub Release. [Release guide](docs/releasing.md)
