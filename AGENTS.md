# Repository principles

- Keep each module independently buildable, testable and publishable. Keep its tests and fixtures with its code.
- Share reusable build conventions. Declare inputs, outputs and task dependencies in the build. Pin versions and verify external inputs at their source.
- Use the checked-in build wrapper locally and in automation. A clean checkout must import in the IDE and generate its own required sources.
- Run independent work in parallel with isolated outputs. Build a candidate once and verify that all consumers use the same bytes.
- Select checks with registered scopes at the beginning of the pull request title. Choose all relevant scopes. Run the same checks against the merged commit.
- Keep workflow orchestration small. Define product behavior and validation in the project so they also run locally.
- Test observable behavior, failures and resource lifetimes. Validate platform behavior on matching hosts and distinguish missing capabilities from successful execution.
- Document every handwritten method and constructor at its declaration. Explain its purpose, observable contract and relevant constraints. Keep shared contracts on the owning type. Avoid filler and duplicated text.
- Update tests and generated API documentation with behavior changes. Preserve public compatibility unless a change is explicitly intended.
- Keep the repository focused on code, tests, build inputs and automation. Keep temporary outputs and credentials out of version control.
- Restrict signing and publication to verified artifacts in trusted release jobs.
- Use English in source comments, documentation, commit messages and pull requests.
