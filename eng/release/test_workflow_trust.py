"""Keep release controls trusted and prevent mutation before real acceptance."""

import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/release"))
import product_release


class WorkflowTrustTests(unittest.TestCase):
    def workflow(self, name):
        return (ROOT / ".github/workflows" / (name + ".yml")).read_text()

    def test_release_version_and_inputs_follow_the_verified_commit(self):
        workflow = self.workflow("build")
        release = self.workflow("release")
        self.assertIn("SOURCE_COMMIT: ${{ needs.tag.outputs.commit }}", release)
        self.assertIn("release_tag_oid: ${{ needs.tag.outputs.tag_oid }}", release)
        self.assertIn("SOURCE_COMMIT: ${{ needs.stamp.outputs.source_commit }}", workflow)
        self.assertIn("fetch-depth: 0", workflow)
        self.assertNotIn("sparse-checkout", workflow)
        self.assertIn('git merge-base --is-ancestor "$TAGGED_COMMIT" HEAD', workflow)
        self.assertIn('test "$PRODUCT" = "$TAGGED_PRODUCT"', workflow)
        self.assertIn('test "$VERSION" = "$TAGGED_VERSION"', workflow)
        self.assertEqual(1, workflow.count("eng/release/check_release_pom.py"))
        self.assertLess(workflow.index("eng/release/release_tag.py check"),
                        workflow.index("eng/release/check_release_pom.py"))
        self.assertEqual(3, workflow.count("pom_sha256: ${{ needs.stamp.outputs.pom_sha256 }}"))
        self.assertIn("needs: [stamp, native]", workflow)
        self.assertIn("needs: [stamp, assemble]", workflow)
        self.assertIn("needs: [stamp, consume]", workflow)
        for runtime in ("linux-x86_64", "macos-aarch64", "windows-x86_64"):
            self.assertIn("runtime: " + runtime, workflow)
        self.assertIn("matrix: *platforms", workflow)

    def test_executable_checkout_is_event_bound_and_isolated_from_shared_caches(self):
        build, release = self.workflow("build"), self.workflow("release")
        for workflow in (build, release):
            self.assertIn("\ncache-mode: none\n", workflow)
            self.assertEqual(1, workflow.count("cache-mode:"))
        self.assertNotIn("inputs.commit", build)
        self.assertNotIn("      commit:", build.split("    outputs:", 1)[0])
        self.assertEqual(1, build.count("uses: actions/checkout@"))
        self.assertEqual(4, build.count("- *checkout"))
        self.assertIn("ref: ${{ github.event_name == 'pull_request' && github.event.pull_request.head.sha || github.sha }}", build)
        self.assertIn('SOURCE_COMMIT=$(git rev-parse HEAD)', build)
        self.assertNotIn("ref: ${{ needs.tag.outputs.commit }}", release)
        action = (ROOT / ".github/actions/mxc-release/action.yml").read_text()
        self.assertIn("$env:SOURCE_COMMIT -cne (git rev-parse HEAD)", action)
        self.assertLess(action.index("release_tag.py check-source"), action.index("git worktree add"))
        self.assertLess(action.index("git worktree add"), action.index("eng/release/stage.py"))
        for workflow, job in ((build, "verify"), (release, "publish"), (release, "github-release")):
            body = workflow.split(f"  {job}:\n", 1)[1]
            self.assertLess(body.index("release_tag.py check-source"), body.index("git switch --detach"))

    def test_rehearsal_uses_verified_inputs_without_publication_credentials(self):
        workflow = self.workflow("build")
        for forbidden in ("secrets.", "maven-central", "contents: write", "product_release.py\" publish "):
            self.assertNotIn(forbidden, workflow)
        verify = workflow.split("  verify:\n", 1)[1]
        retain = 'git worktree add --detach "$RUNNER_TEMP/release-control" HEAD'
        self.assertLess(verify.index(retain), verify.index('git switch --detach "$SOURCE_COMMIT"'))
        self.assertLess(verify.index("eng/release/verify.py"), verify.index("--check-consumer"))
        self.assertIn('product_release.py" rehearse mxc', verify)
        self.assertIn('--candidate-sha256 "$DIGEST"', verify)
        self.assertLess(verify.index("--check-consumer"), verify.index("uses: actions/upload-artifact@"))
        self.assertIn("if-no-files-found: error", verify)
        self.assertNotIn("always()", verify)

    def test_full_acceptance_retains_the_documented_native_image_toolchain(self):
        action = (ROOT / ".github/actions/mxc-release/action.yml").read_text()
        setup = action.split("uses: graalvm/setup-graalvm@", 1)[1].split("    - name:", 1)[0]
        self.assertIn("aa9f8f0403ea5923f3136e7d965d41f98c28ac37", setup)
        self.assertIn("if: inputs.stage == 'consume'", setup)
        self.assertIn("distribution: graalvm-community", setup)
        self.assertIn("version: '25.6.5.1'", setup)
        self.assertIn("java-version: '25'", setup)
        self.assertIn("check-for-updates: false", setup)
        self.assertLess(action.index("uses: graalvm/setup-graalvm@"), action.index("eng/release/stage.py"))

    def test_publish_and_readback_keep_trusted_helpers_and_existing_release_guards(self):
        workflow = self.workflow("release")
        self.assertNotIn("eng/ci/", workflow)
        self.assertNotIn("scripts/ci/", workflow)
        self.assertNotIn("check_release_pom", workflow)
        self.assertNotIn("set-release-version", workflow)
        self.assertNotIn("./mvnw", workflow)
        self.assertIn("python3 -m unittest discover -s eng/release -v", workflow)
        publish = workflow.split("  publish:\n", 1)[1].split("  github-release:\n", 1)[0]
        self.assertIn("needs: [tag, build, security]", publish)
        self.assertIn("if: github.ref == 'refs/heads/main'", publish)
        self.assertIn("environment: maven-central", publish)
        self.assertIn("CANDIDATE_DIGEST: ${{ needs.build.outputs.candidate_digest }}", publish)
        self.assertIn('--expected-digest "$CANDIDATE_DIGEST"', publish)
        self.assertEqual(3, publish.count('--candidate-sha256 "$CANDIDATE_DIGEST"'))
        self.assertLess(publish.index("eng/release/verify.py"), publish.index("secrets."))
        self.assertIn('git worktree add --detach "$RUNNER_TEMP/release-control" "$GITHUB_SHA"', publish)
        for command in ("status", "publish", "verify"):
            self.assertIn(f'python3 "$RUNNER_TEMP/release-control/eng/release/product_release.py" {command}', publish)
        for secret in ("CENTRAL_USERNAME", "CENTRAL_PASSWORD", "MAVEN_GPG_KEY", "MAVEN_GPG_PASSPHRASE"):
            self.assertIn(f"{secret}: ${{{{ secrets.{secret} }}}}", publish)
        self.assertIn("working-directory: ${{ runner.temp }}/release-control\n"
                      "        run: python3 eng/release/release_tag.py check", publish)
        self.assertIn('python3 "$RUNNER_TEMP/release-control/eng/release/release_notes.py"', workflow)
        self.assertIn("github.repository == 'IzuLoom/Korda' && github.ref == 'refs/heads/main'", workflow)

    def test_tag_adapter_forwards_event_data_without_executing_tagged_source(self):
        workflow = self.workflow("release-tag")
        self.assertNotIn("actions/checkout", workflow)
        self.assertNotIn("python3", workflow)
        self.assertIn("github.event.created", workflow)
        self.assertIn("!github.event.forced && !github.event.deleted", workflow)
        self.assertIn('select(.object.type == "tag")', workflow)
        self.assertIn("{ref, before, after, created, deleted, forced}", workflow)
        self.assertIn('"$GITHUB_EVENT_PATH" | gh api', workflow)
        self.assertIn("/dispatches\" --method POST --input -", workflow)

    def test_mxc_signing_requires_the_approved_digest_before_any_mutation(self):
        with tempfile.TemporaryDirectory() as directory:
            candidate = Path(directory)
            files = product_release.artifacts(["mxc"], "0.2.37")
            for path in files:
                output = candidate / path
                output.parent.mkdir(parents=True, exist_ok=True)
                if path.suffix == ".pom":
                    output.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0">'
                                      '<groupId>io.github.izuloom.korda</groupId><artifactId>mxc</artifactId>'
                                      '<version>0.2.37</version></project>')
                else:
                    output.write_bytes(b"controlled accepted-byte fixture")
            before = {path: (candidate / path).read_bytes() for path in files}
            for operation in ("bundle", "publish"):
                arguments = ["product_release.py", operation, "mxc", "0.2.37", str(candidate)]
                with self.subTest(operation=operation), \
                        patch.object(sys, "argv", arguments), \
                        patch("product_release.load_products", return_value={"mxc": {"packages": ["mxc"]}}), \
                        patch("product_release.subprocess.run") as execute, \
                        patch("product_release.subprocess.check_output") as output, \
                        patch("product_release.check_tag") as tag, \
                        patch("product_release.upload") as upload, \
                        contextlib.redirect_stderr(io.StringIO()) as error:
                    with self.assertRaises(SystemExit) as stopped:
                        product_release.main()
                    self.assertEqual(2, stopped.exception.code)
                    self.assertIn("Signing requires the verified candidate digest", error.getvalue())
                    execute.assert_not_called()
                    output.assert_not_called()
                    tag.assert_not_called()
                    upload.assert_not_called()
                self.assertEqual(before, {path: (candidate / path).read_bytes() for path in files})
