# Publishing a product

**Release Product** publishes all Maven packages registered to the selected product at one version. The first planned release, `mxc/v0.1.0`, contains `io.github.izuloom.korda:mxc:0.1.0`. The verified Central namespace `io.github.izuloom` covers the group `io.github.izuloom.korda`. [Central namespace rules](https://central.sonatype.org/faq/namespaces-vs-groupids/)

## Publish from GitHub Actions

1. Review the implementation PR into `mxc`. Once it lands, review the separate promotion PR from `mxc` into `main`. Both merges run validation with the checked-in `0-SNAPSHOT` version.
2. Once the workflow is on `main`, open **Actions → Release Product → Run workflow**. Under **Use workflow from**, select `main`. For the first release, choose product `mxc` from the dropdown and enter version `0.1.0`. Use three decimal numbers with no leading zeroes, such as `1.0.1` for a later release.
3. Click **Run workflow**. The run pins the selected `main` commit, creates the annotated tag `mxc/v0.1.0` and sets the package versions in its checkout. Follow the run through Maven Central verification and the GitHub Release.

The [product catalog](../products.json) lists each product's Maven packages. When registering a product, add its packages to the root reactor, update the catalog and run `python3 scripts/ci/sync_product_choices.py` to refresh the dropdown. CI checks that it matches the catalog. For subsequent releases, enter the new version in the workflow form. The source POMs keep their development versions.

## Publish by pushing a tag

A maintainer can also push a new annotated `<product>/vX.Y.Z` tag pointing directly to a reviewed commit in `main` history. These commands start the first MXC release from the current `main`.

```sh
git switch main
git pull --ff-only origin main
git tag -a mxc/v0.1.0 -m "Release mxc 0.1.0"
git push origin refs/tags/mxc/v0.1.0
```

The tag push forwards the tag identity to **Release Product** on `main` for verification and publication. Repository rules protect product tags against updates and deletions. Both entry points use GitHub's built-in workflow token to manage the release. To preview the first version locally, run the following in a disposable checkout.

```sh
scripts/ci/set-release-version.sh mxc 0.1.0
./mvnw -f modules/mxc/pom.xml verify
java -jar modules/mxc/target/mxc-0.1.0.jar
```

## Verify publication and release notes

The workflow builds and tests the versioned packages. For MXC it runs the packaged entry point on the JVM and as a GraalVM native executable. It signs the POM, binary JAR, sources JAR and Javadoc JAR of each package and compares the deliverables with the tested build before upload.

After the Central Portal publishes the version, CI compares every package's public files with the tested artifacts. For MXC, it also runs the JAR downloaded from Maven Central. Once all checks pass, CI creates the GitHub Release for the product tag. For the first release, verify the [public MXC POM](https://repo.maven.apache.org/maven2/io/github/izuloom/korda/mxc/0.1.0/mxc-0.1.0.pom) and [MXC GitHub Release](https://github.com/IzuLoom/Korda/releases/tag/mxc/v0.1.0).

The changelog covers changes to the product's registry entry and package directories, the shared Maven Wrapper and the repository license. It lists relevant merged pull requests, direct commits and contributors since the highest lower published version of the same product in the tagged commit's history. The first release covers the product's full history.

If publication is interrupted, inspect the Portal deployment and public coordinates first. Allow an in-progress deployment to finish, then rerun the original Actions run to keep the same commit and tag. CI checks existing public artifacts before completing the GitHub Release. If the public files differ from the tested build, investigate and release a corrected version under a new tag. [Portal deployment states](https://central.sonatype.org/publish/publish-portal-guide/) · [Central immutability](https://central.sonatype.org/publish/requirements/immutability/)

## Configure the publishing identity

Open the `maven-central` environment in **Settings → Environments**. Under **Deployment branches and tags**, allow only the `main` branch. Both release entry points use that branch's workflow to access these four **Environment secrets**.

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
