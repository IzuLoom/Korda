# Repository guidelines

- Register standalone packages in the root reactor. In `products.json`, assign each package to one product. Run `python3 scripts/ci/sync_product_choices.py` when registering a product. Its packages share one release version.
- Use English for documentation, comments, CI messages and pull requests. Run `./mvnw verify` to check the reactor.
- `python3 scripts/ci/plan.py BASE HEAD` selects changed modules and affected consumers. Shared build changes check all modules. Documentation-only changes skip product builds.
- Review integration and promotion separately. On the default branch, run **Release Product**, select the product and enter its version. Alternatively, push an annotated `<product>/vX.Y.Z` tag on default branch history. CI verifies every package on Maven Central before publishing the product changelog in a GitHub Release. See the [release guide](docs/releasing.md).
- Across Korda repositories, use the exact GitHub Actions check name `CI / Verification` as the sole required status check for pull requests and merge queues. Always run the gate, including for documentation-only changes. Keep the diff plan, required jobs and permitted skips in CI as modules and test types evolve.
