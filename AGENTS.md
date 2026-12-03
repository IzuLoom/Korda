# Repository guidelines

- Register each independent Maven product in the root reactor. Keep its API, tests and examples together under `modules/`. Document resource ownership and performance guarantees.
- Use English for documentation, comments, CI messages and pull requests. Run `./mvnw verify` to build and test the reactor.
- Run `python3 scripts/ci/plan.py BASE HEAD` to see which modules and dependent consumers the diff affects. Shared build changes select all modules. Documentation-only changes skip product builds.
- Review the product integration branch and its promotion to the default branch in separate pull requests. A maintainer pushes an annotated tag on the default branch’s history to set the release version. CI verifies the Maven Central artifacts before creating the GitHub Release. See the [release guide](docs/releasing.md).
