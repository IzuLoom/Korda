# Working on Korda

## Product boundaries

- Put each independently released Maven product in `modules/<artifactId>/`. Register it in the root reactor and give its own POM an explicit group ID, artifact ID and version. The root POM aggregates local builds. A standalone consumer resolves the product using its published POM.
- Use Java for the public API and Kotlin for domain-specific DSLs where they help callers. For an FFM binding, keep the native boundary at a C ABI. Document supported platforms, ownership, lifetimes, thread access and error handling. Pair performance claims with a repeatable measurement.
- Keep the JVM and GraalVM Native Image entry points usable. Update the packaged consumer example and tests together when changing a public API.

## CI and the Git diff

- CI compares **committed Git trees**. To preview a topic branch against its product branch, run `python3 scripts/ci/plan.py "$(git merge-base origin/mxc HEAD)" HEAD`. To check a promotion's version changes, use `--check-versions` with the base of the promotion. `--full` selects all current products for verification.
- The planner discovers product POMs and follows sibling Maven dependencies to select affected consumers. A change to a shared build or CI file checks every product. Documentation-only changes skip product builds. A product test change checks that product. Changing code, packaged resources or the product POM requires a fresh version when promoting to `main`.
- Treat `modules` in the JSON output as the validation scope and `releases` as publication candidates. The release job separately checks the GitHub event and the merged PR. Extend the planner and its tests when adding new shared inputs or changing which files enter a product's JAR.
- Run `python3 -m unittest discover -s scripts/ci -v` after editing the planner. Run `./mvnw verify` for the reactor, or `./mvnw -pl modules/mxc -am verify` for MXC and its prerequisites. The packaged CLI must print `Hello, World!` on both the JVM and Native Image.
- GitHub runs dependency review on PRs and Gitleaks on commits. Changes that select a product build also run CodeQL for Java, Python and Actions. The `Verify` job requires each selected check to succeed.

## Branches and publishing

Open MXC implementation PRs against `mxc`. The maintainer merges the reviewed PR, then promotes `mxc` to `main` in a separate PR. Publication requires a validated main commit whose SHA matches the merge of that same-repository promotion PR. Register the integration branch when adding a new release route. Use the [release guide](docs/releasing.md) for credentials, first publication and recovery.
