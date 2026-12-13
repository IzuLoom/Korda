# Fixed CycloneDX validation input

The three JSON files are unmodified official CycloneDX 1.6 schema inputs from
`CycloneDX/specification` commit
`55343ba19dee1785acf1ce9191540d5fd7b590db` (tag `1.6`):

https://github.com/CycloneDX/specification/tree/55343ba19dee1785acf1ce9191540d5fd7b590db/schema

| File | SHA-256 |
| --- | --- |
| `bom-1.6.schema.json` | `3e92dddbc30cf7f6a02b80f0942b1a4cfd4fb1c26f1dfc4310afa9d613cafb93` |
| `spdx.schema.json` | `baa9d3bd1ed57b6751b0887edead6b5063ff53ff7429cf85d476c6c94af0166e` |
| `jsf-0.82.schema.json` | `8bae002c25e723db7ee1f26afde680ae1a2b1a8f6b4b4b0fd65dc3becb090aae` |

`sbom.py` verifies these exact hashes and resolves references solely from the
local registry. The adjacent `LICENSE` retains the upstream Apache-2.0 terms.
These build-time validation inputs are not product JAR resources.
