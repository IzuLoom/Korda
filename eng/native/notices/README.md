# Retained upstream notices

Cargo supplies the license expressions and source directories for the exact
target-specific production dependency graph. `dependencies.py` copies each
package's retained license and notice texts into the runtime inventory. It fails
if a package lacks either a declared expression or an actual notice.

The published `flatbuffers` 25.12.19 crate does not include its root license.
Its `.cargo_vcs_info.json` identifies source commit
`7e163021e59cca4f8e1e35a7c828b5c6b7915953`. The unmodified Apache-2.0 text in
`flatbuffers-25.12.19/LICENSE` is retained from that exact commit:

https://github.com/google/flatbuffers/blob/7e163021e59cca4f8e1e35a7c828b5c6b7915953/LICENSE

The generator verifies both the crate's source identity and the notice's SHA-256
`cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30`.

The published `tracelogging` 1.2.4 and `tracelogging_macros` 1.2.3 crates also
omit their root license. Their `.cargo_vcs_info.json` records identify distinct
commits. Both commits have the same MIT license bytes, kept in
`tracelogging/LICENSE` with SHA-256
`7dc541691bf807a74bf7c1090662712af131571f9be8fb8a6f6c1e6dbfbe2fbb`.

- [Source license for tracelogging 1.2.4](https://github.com/microsoft/tracelogging/blob/bdd914bd827ff6b9d6d65972d622834fdf04518a/LICENSE)
- [Source license for tracelogging_macros 1.2.3](https://github.com/microsoft/tracelogging/blob/4d3c8b02da568d34daf977db7052a819ab4b18ec/LICENSE)
