# Publishing a product

The first release is `io.github.izuloom.korda:mxc:0.1.0`. The verified Central namespace `io.github.izuloom` covers the group `io.github.izuloom.korda`. [Central namespace rules](https://central.sonatype.org/faq/namespaces-vs-groupids/)

## Configure the publishing identity

Open the `maven-central` environment in the repository's **Settings → Environments**. Its deployment branch rule allows `main`. Set these four **Environment secrets** before merging the promotion PR.

| Secret | Value |
| --- | --- |
| `CENTRAL_USERNAME` | The username generated with the Central Portal publishing token |
| `CENTRAL_PASSWORD` | The password generated with the same token |
| `MAVEN_GPG_KEY` | The complete ASCII-armored, passphrase-protected OpenPGP private signing key, including its header and footer |
| `MAVEN_GPG_PASSPHRASE` | The passphrase that unlocks the signing key |

The two token fields authenticate the uploader. The OpenPGP key signs the POM, binary JAR, sources JAR and Javadoc JAR. Register the corresponding public key with a keyserver supported by Central. [Portal token instructions](https://central.sonatype.org/publish/generate-portal-token/) · [Central signing requirements](https://central.sonatype.org/publish/requirements/gpg/)

The initial MXC signing key is **IzuLoom Korda Release Signing**. Its full fingerprint is `3AC5 AAAA DB4A 7585 72F9 179C B01C D5FC 77FF 362A` and its expiry date is 2028-12-02 (UTC). [Public key on Ubuntu's keyserver](https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x3AC5AAAADB4A758572F9179CB01CD5FC77FF362A)

For an existing signing key, get its full fingerprint with `gpg --list-secret-keys --keyid-format long`. If you need a new one, create a passphrase-protected signing key with `gpg --full-generate-key` and keep a private backup. With the full primary-key fingerprint assigned to `signing_fingerprint`, these commands register the public key and transfer the armored private key directly to the GitHub environment.

```sh
gpg --keyserver hkps://keyserver.ubuntu.com --send-keys "$signing_fingerprint"
gpg --armor --export-secret-keys "$signing_fingerprint" |
  gh secret set MAVEN_GPG_KEY --repo IzuLoom/Korda --env maven-central
gh secret set MAVEN_GPG_PASSPHRASE --repo IzuLoom/Korda --env maven-central
gh secret list --repo IzuLoom/Korda --env maven-central
```

The last command lists names and update times. Verify the public fingerprint independently on the keyserver before the first release.

## Promote a version

1. Prepare the product POM, public example and tests on a topic branch. Open a PR into `mxc` and review the selected module checks.
2. After the maintainer merges that PR, open a separate promotion PR from `mxc` into `main`. Review the full promotion diff, coordinates and CI results. Give each product with changed deliverables a fresh version.
3. When the maintainer approves and merges the promotion, main CI verifies the merged revision and its associated PR. The publication job uses `maven-central` to sign the selected product. In the same Maven session it compares all four deliverables with the checksums from the tested build, then submits them to the Central Portal for automatic publication.
4. Follow the publishing job and the Portal deployment to completion. Verify the [published POM](https://repo.maven.apache.org/maven2/io/github/izuloom/korda/mxc/0.1.0/mxc-0.1.0.pom) and resolve the coordinate from a clean consumer.

If publication is interrupted, check the Portal deployment state and the public coordinate before retrying the original run. A deployment that is still processing may already own that version. Central releases are immutable. [Portal deployment states](https://central.sonatype.org/publish/publish-portal-guide/) · [Immutability](https://central.sonatype.org/publish/requirements/immutability/)
