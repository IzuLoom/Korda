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
This retained source notice is a build input, not an invented dependency license.
