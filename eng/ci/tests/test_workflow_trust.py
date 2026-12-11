"""Keep release controls trusted and prevent mutation before real acceptance."""

import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "eng/ci"))
import product_release


class WorkflowTrustTests(unittest.TestCase):
    def workflow(self, name):
        return (ROOT / ".github/workflows" / (name + ".yml")).read_text()

    def test_candidate_acceptance_uses_complete_triggering_controls_and_explicit_inputs(self):
        workflow = self.workflow("build")
        retain = 'git worktree add --detach "$RUNNER_TEMP/release-control" "$GITHUB_SHA"'
        select = 'git switch --detach "$TAGGED_COMMIT"'
        execute = "python3 eng/ci/run.py --check mxc-release-acceptance"
        self.assertIn("ref: ${{ github.sha }}", workflow)
        self.assertIn("fetch-depth: 0", workflow)
        self.assertNotIn("sparse-checkout", workflow)
        self.assertLess(workflow.index(retain), workflow.index(select))
        self.assertLess(workflow.index(select), workflow.index(execute))
        acceptance = workflow.split("- name: Run full candidate acceptance using trusted controls", 1)[1]
        acceptance = acceptance.split("      - name:", 1)[0]
        self.assertIn("working-directory: ${{ runner.temp }}/release-control", acceptance)
        for name, value in {
            "SOURCE_ROOT": "${{ github.workspace }}",
            "SOURCE": "${{ steps.tag.outputs.commit || github.sha }}",
            "PRODUCT": "${{ inputs.product }}",
            "MODULE": "${{ inputs.module }}",
            "VERSION": "${{ inputs.version }}",
            "CANDIDATE": "${{ runner.temp }}/candidate",
        }.items():
            self.assertIn(f"MXC_RELEASE_{name}: {value}", acceptance)
        # Source checks, the one stamp and exact candidate tests belong to the
        # full acceptance owner; inline shortcuts cannot claim this evidence.
        for shortcut in ("check_release_pom", "set-release-version", "./mvnw", "clean verify",
                         "--check mxc-foundation", "--check mxc-consumers", "--check mxc-jvm-tests"):
            self.assertNotIn(shortcut, workflow)
        self.assertLess(workflow.index(execute), workflow.index("uses: actions/upload-artifact@"))
        retain_artifacts = workflow.split("- name: Retain the verified product", 1)[1]
        self.assertIn("if: inputs.product != '' && inputs.release_tag_oid != ''", retain_artifacts)
        self.assertNotIn("always()", retain_artifacts)
        self.assertIn("if-no-files-found: error", retain_artifacts)

    def test_full_acceptance_retains_the_documented_native_image_toolchain(self):
        workflow = self.workflow("build")
        setup = workflow.split("uses: graalvm/setup-graalvm@", 1)[1].split("      - name:", 1)[0]
        self.assertIn("aa9f8f0403ea5923f3136e7d965d41f98c28ac37", setup)
        self.assertIn("distribution: graalvm-community", setup)
        self.assertIn("version: '25.6.5.1'", setup)
        self.assertIn("java-version: '25'", setup)
        self.assertIn("check-for-updates: false", setup)
        self.assertLess(workflow.index("uses: graalvm/setup-graalvm@"),
                        workflow.index("python3 eng/ci/run.py --check mxc-release-acceptance"))

    def test_publish_and_readback_keep_trusted_helpers_and_existing_release_guards(self):
        workflow = self.workflow("release")
        self.assertNotIn("python3 scripts/ci/", workflow)
        self.assertNotIn("release-control/scripts/ci/", workflow)
        self.assertNotIn("check_release_pom", workflow)
        self.assertNotIn("set-release-version", workflow)
        self.assertNotIn("./mvnw", workflow)
        self.assertIn("python3 eng/ci/run.py --check mxc-ci", workflow)
        publish = workflow.split("  publish:\n", 1)[1].split("  github-release:\n", 1)[0]
        self.assertIn("needs: [tag, build, security]", publish)
        self.assertIn("if: github.ref == 'refs/heads/main'", publish)
        self.assertIn("environment: maven-central", publish)
        self.assertIn('git worktree add --detach "$RUNNER_TEMP/release-control" "$GITHUB_SHA"', publish)
        for command in ("status", "publish", "verify"):
            self.assertIn(f'python3 "$RUNNER_TEMP/release-control/eng/ci/product_release.py" {command}', publish)
        for secret in ("CENTRAL_USERNAME", "CENTRAL_PASSWORD", "MAVEN_GPG_KEY", "MAVEN_GPG_PASSPHRASE"):
            self.assertIn(f"{secret}: ${{{{ secrets.{secret} }}}}", publish)
        self.assertIn("working-directory: ${{ runner.temp }}/release-control\n"
                      "        run: python3 eng/ci/release_tag.py check", publish)
        self.assertIn('python3 "$RUNNER_TEMP/release-control/eng/ci/release_notes.py"', workflow)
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

    def test_missing_trusted_owner_blocks_before_any_candidate_mutation(self):
        # This exercises actual Git worktrees and the real dispatcher. The
        # adversarial source fixture is not an SDK acceptance implementation.
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            source = temporary / "source"
            source.mkdir()

            def git(*arguments):
                return subprocess.check_output(["git", *arguments], cwd=source, text=True,
                                               stderr=subprocess.PIPE).strip()

            git("init", "--quiet", "--initial-branch=mxc")
            git("config", "user.name", "CI fixture")
            git("config", "user.email", "ci@example.invalid")
            git("config", "commit.gpgsign", "false")
            controls = source / "eng/ci"
            controls.mkdir(parents=True)
            for name in ("run.py", "checks.py", "registry.py", "plan.py", "products.py"):
                shutil.copyfile(ROOT / "eng/ci" / name, controls / name)
            pom = source / "modules/mxc/pom.xml"
            pom.parent.mkdir(parents=True)
            pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0">'
                           '<modelVersion>4.0.0</modelVersion><groupId>io.github.izuloom.korda</groupId>'
                           '<artifactId>mxc</artifactId><version>0-SNAPSHOT</version></project>')
            (source / "products.json").write_text(json.dumps({"mxc": {"packages": ["mxc"]}}))
            git("add", ".")
            git("commit", "--quiet", "-m", "trusted control fixture without release owner")
            triggering = git("rev-parse", "HEAD")

            malicious = ("import os\nfrom pathlib import Path\n"
                         "root = Path(os.environ['MXC_RELEASE_SOURCE_ROOT'])\n"
                         "(root / 'UNTRUSTED_CONTROL_RAN').write_text('bad')\n"
                         "(root / 'modules/mxc/pom.xml').write_text('restamped')\n")
            (controls / "run.py").write_text(malicious)
            driver = source / "eng/release/check.py"
            driver.parent.mkdir(parents=True)
            driver.write_text(malicious)
            git("add", ".")
            git("commit", "--quiet", "-m", "untrusted candidate driver fixture")
            candidate_source = git("rev-parse", "HEAD")
            control = temporary / "release-control"
            git("worktree", "add", "--detach", str(control), triggering)
            before = pom.read_bytes()
            candidate = temporary / "candidate"
            environment = dict(os.environ, MXC_RELEASE_SOURCE_ROOT=str(source),
                               MXC_RELEASE_SOURCE=candidate_source, MXC_RELEASE_PRODUCT="mxc",
                               MXC_RELEASE_MODULE="", MXC_RELEASE_VERSION="0.0.37",
                               MXC_RELEASE_CANDIDATE=str(candidate))
            dispatch = ("import platform, sys\n"
                        "platform.system = lambda: 'Linux'\n"
                        "platform.machine = lambda: 'x86_64'\n"
                        "sys.path.insert(0, 'eng/ci')\n"
                        "from run import main\n"
                        "raise SystemExit(main())\n")
            result = subprocess.run([sys.executable, "-c", dispatch, "--check", "mxc-release-acceptance"],
                                    cwd=control, env=environment, text=True, capture_output=True)
            self.assertEqual(2, result.returncode, result.stdout + result.stderr)
            self.assertIn("BLOCKED mxc-release-acceptance", result.stderr)
            self.assertIn("Required task-owned driver is unavailable: eng/release/check.py", result.stderr)
            self.assertEqual(before, pom.read_bytes())
            self.assertFalse((source / "UNTRUSTED_CONTROL_RAN").exists())
            self.assertFalse(candidate.exists())

    def test_mxc_signing_blocks_before_rebuild_sign_upload_or_candidate_changes(self):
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
                    self.assertIn("Exact-candidate MXC signing must be implemented by RELEASE-ACCEPTANCE", error.getvalue())
                    execute.assert_not_called()
                    output.assert_not_called()
                    tag.assert_not_called()
                    upload.assert_not_called()
                self.assertEqual(before, {path: (candidate / path).read_bytes() for path in files})
