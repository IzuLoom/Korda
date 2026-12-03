# Publishing a product

The first planned MXC tag, `v0.1.0`, publishes `io.github.izuloom.korda:mxc:0.1.0`. The verified Central namespace `io.github.izuloom` covers the group `io.github.izuloom.korda`. [Central namespace rules](https://central.sonatype.org/faq/namespaces-vs-groupids/)

## Configure the publishing identity

Open the `maven-central` environment in the repository's **Settings → Environments**. Under **Deployment branches and tags**, allow only the tag pattern `v*`. Set these four **Environment secrets** before pushing a release tag.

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

## Promote the reviewed changes

1. Open the implementation PR against `mxc` and review its selected module checks. Keep `0-SNAPSHOT` in the MXC POM.
2. After the maintainer merges that PR and requests promotion, open a separate PR from `mxc` into `main`. Review the full diff and CI results. The merge runs ordinary CI.

## Publish an MXC version

MXC owns stable tags of the form `vMAJOR.MINOR.PATCH`, using three decimal numbers with no leading zeroes. Repository admins can create these tags. Repository rules block updates and deletions after creation. The version always comes from the tag. For example, `v1.0.1` selects `io.github.izuloom.korda:mxc:1.0.1`.

To publish the first version from the current `main`, run the following commands. For a later release, replace `0.1.0` with the new version.

```sh
git switch main
git pull --ff-only origin main
git tag -a v0.1.0 -m "Release 0.1.0"
git push origin v0.1.0
```

The release workflow checks that the push created a new annotated tag pointing directly at the intended commit in `main` history. In each build checkout it synchronizes the product POM with the tag version. The source branch keeps its development version. To preview the first release locally, run the following in a disposable checkout.

```sh
scripts/ci/set-release-version.sh mxc 0.1.0
./mvnw -f modules/mxc/pom.xml verify
java -jar modules/mxc/target/mxc-0.1.0.jar
```

## Verify publication and release notes

The tag workflow builds and tests the versioned MXC package on the JVM and as a GraalVM native executable. It uses the `maven-central` environment to sign the POM, binary JAR, sources JAR and Javadoc JAR. Before upload, it compares all four deliverables with the verified build.

After the Central Portal publishes the version, CI downloads the four files from Maven Central, checks them against the tested artifacts and runs the downloaded MXC JAR. Only then does it create the GitHub Release for the same tag. GitHub generates notes from merged pull requests, credits contributors and links to the changelog. [GitHub release notes](https://docs.github.com/en/repositories/releasing-projects-on-github/automatically-generated-release-notes)

For the first release, check the public POM and GitHub Release after the run completes. [MXC 0.1.0 POM](https://repo.maven.apache.org/maven2/io/github/izuloom/korda/mxc/0.1.0/mxc-0.1.0.pom) · [MXC v0.1.0 Release](https://github.com/IzuLoom/Korda/releases/tag/v0.1.0)

If publication is interrupted, inspect the Portal deployment and public coordinate before rerunning the original workflow. Allow an in-progress deployment to finish. On a rerun, CI verifies an existing public version against the tested files before completing the GitHub Release. If published bytes differ, investigate the discrepancy and use a fresh tag for a corrected version. Central releases are immutable. [Portal deployment states](https://central.sonatype.org/publish/publish-portal-guide/) · [Immutability](https://central.sonatype.org/publish/requirements/immutability/)
