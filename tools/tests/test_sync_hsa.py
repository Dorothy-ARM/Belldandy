import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import sync_hsa as sync


def release(tag, code=10508):
    return dict(tag_name=tag, draft=False, prerelease=False,
                body=f"## Belldandy (1.5.0-en.9, build {code})\n{sync.CERT}")


class StableUpdateTest(unittest.TestCase):
    def test_belldandy_patch_version_is_independent_of_upstream(self):
        previous = release("en-v1.0.0", 10000)
        self.assertEqual(sync.plan(release("v1.7.0"), previous), {
            "tag": "v1.7.0", "previous": "en-v1.0.0", "release": "en-v1.0.1",
            "code": "10001", "name": "1.0.1",
        })

    def test_fork_release_defaults_and_signing_identity(self):
        path = ROOT / ".github/workflows/build-fork-apk.yml"
        workflow = yaml.safe_load(path.read_text(encoding="utf8"))
        inputs = workflow["on"]["workflow_dispatch"]["inputs"]
        self.assertEqual(inputs["application_id"]["default"], "misaka.dorothy1210.belldandy")
        self.assertEqual(inputs["application_id_suffix"]["default"], "")
        self.assertEqual(inputs["fork_icon"]["default"], "belldandy")
        self.assertEqual(inputs["expected_cert_sha256"]["default"], "")
        steps = workflow["jobs"]["build-apk"]["steps"]
        verify = next(step["run"] for step in steps if step.get("id") == "verify_apk")
        cert = "5815386cb0ba329b1c87ab16ac318e4bc652d49945571f6fb024a6610910fc36"
        self.assertIn(f'expected_cert="{cert}"', verify)
        self.assertIn('"${cert_sha256}" != "${expected_cert}"', verify)

    def test_fork_input_validation(self):
        path = ROOT / ".github/workflows/build-fork-apk.yml"
        workflow = yaml.safe_load(path.read_text(encoding="utf8"))
        validate = workflow["jobs"]["verify"]["steps"][0]["run"]
        app_id = "misaka.dorothy1210.belldandy"
        for package, suffix, icon, tag, valid in [
            (app_id, "", "belldandy", "en-v1.0.0", True),
            ("", ".en", "belldandy", "", True),
            ("", "", "default", "", True),
            ("example.custom_2", "", "default", "", True),
            (app_id, ".en", "belldandy", "", False),
            ("", "", "belldandy", "", False),
            ("example.custom", "", "belldandy", "", False),
            ("Bad.id", "", "default", "", False),
            ("single", "", "default", "", False),
            (app_id, "", "belldandy", "v1.0.0", False),
        ]:
            with self.subTest(package=package, suffix=suffix, icon=icon, tag=tag):
                env = dict(os.environ, INPUT_APP_ID=package, INPUT_SUFFIX=suffix, INPUT_FORK_ICON=icon,
                           INPUT_RELEASE_TAG=tag, INPUT_VERSION_CODE="10000", INPUT_BUILD_TYPE="release",
                           EXPECTED_COMMIT="")
                result = subprocess.run(["bash", "-c", validate], env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0 if valid else 1, result.stderr)

    def test_skip_duplicate_and_downgrade(self):
        for tag in ("v1.5.0", "v1.4.9"):
            self.assertIsNone(sync.plan(release(tag), release("en-v1.5.0-9")))

    def test_monotonic_even_when_patch_code_is_lower_than_fork_build(self):
        previous = release("en-v1.5.0-9")
        self.assertEqual(sync.plan(release("v1.5.1"), previous), {
            "tag": "v1.5.1", "previous": "en-v1.5.0-9", "release": "en-v1.5.1-1",
            "code": "10509", "name": "1.5.1-en.1",
        })
        self.assertEqual(sync.plan(release("v1.6.0"), previous)["code"], "10600")

    def test_reject_preview_malformed_and_unknown_identity(self):
        previous = release("en-v1.5.0-9")
        for data in [release("v1.6.0-beta"), release("apk-preview-123"),
                     dict(release("v1.6.0"), draft=True), dict(release("v1.6.0"), prerelease=True)]:
            with self.assertRaises(ValueError):
                sync.plan(data, previous)
        for body in ["", "build 10508)", sync.CERT]:
            with self.assertRaises(ValueError):
                sync.plan(release("v1.6.0"), dict(previous, body=body))

    def test_signed_job_never_executes_candidate_and_dispatch_is_pinned(self):
        workflows = ROOT / ".github/workflows"
        build = yaml.safe_load((workflows / "build-fork-apk.yml").read_text(encoding="utf8"))
        jobs = build["jobs"]
        self.assertNotIn("ANDROID_KEYSTORE", str(jobs["assemble"]))
        self.assertNotIn("checkout@", str(jobs["build-apk"]))
        self.assertNotIn("gradlew", str(jobs["build-apk"]))
        self.assertIn("apksigner", str(jobs["build-apk"]))
        self.assertIn("expected_commit", build["on"]["workflow_dispatch"]["inputs"])
        self.assertIn(sync.CERT, str(jobs["build-apk"]))
        workflow = yaml.safe_load((workflows / "sync-hsa.yml").read_text(encoding="utf8"))
        self.assertEqual({"workflow_dispatch"}, set(workflow["on"]))
        self.assertFalse(workflow["on"]["workflow_dispatch"]["inputs"]["publish_after_checks"]["default"])
        self.assertIn("inputs.publish_after_checks", workflow["jobs"]["sync"]["steps"][-1]["if"])
        steps = workflow["jobs"]["sync"]["steps"]
        self.assertIn("gh run watch", steps[-2]["run"])
        self.assertIn("--exit-status", steps[-2]["run"])
        self.assertIn('expected_commit="$SHA"', steps[-1]["run"])
        self.assertIn("-f application_id=misaka.dorothy1210.belldandy", steps[-1]["run"])
        self.assertNotIn("-f application_id_suffix=", steps[-1]["run"])

    def test_merge_in_disposable_clone_keeps_workflows_and_blocks_source_conflicts(self):
        for conflict in ("source", "extension", None):
            with self.subTest(conflict=conflict), tempfile.TemporaryDirectory() as tmp:
                before = os.getcwd()
                os.chdir(tmp)
                try:
                    self.exercise_merge(conflict)
                finally:
                    os.chdir(before)

    def exercise_merge(self, conflict):
        sync.git("init", "-q", "-b", "main")
        sync.git("config", "user.email", "fixture@example.com")
        sync.git("config", "user.name", "Test")
        script = Path("tools/sync_hsa.py")
        ci = Path(".github/workflows/ci.yml")
        script.parent.mkdir()
        ci.parent.mkdir(parents=True)
        ci.write_text("old\n")
        original = Path("app/src/main/assets/hoshi-web/shared/selection.js")
        original.parent.mkdir(parents=True)
        original.write_text("common\n1\n2\n3\n4\n5\nold\n", newline="\n")
        app = Path("app.txt")
        app.write_text("old\n")
        sync.git("add", ".")
        sync.git("commit", "-qm", "base")
        base_version = sync.sha("HEAD")
        sync.git("switch", "-qc", "upstream")
        original.write_text(original.read_text().replace("old", "next"), newline="\n")
        ci.write_text("upstream\n")
        app.write_text("new\n")
        sync.git("commit", "-qam", "release")
        target = sync.sha("HEAD")
        sync.git("switch", "-q", "main")
        ci.write_text("fork\n")
        script.write_text("local\n")
        for name in ["merge_english.py", "verify_hsa.py"]:
            Path("tools", name).write_text("local\n")
        pin = Path("tools/hsa-base.txt")
        pin.write_text(base_version)
        extension = Path("app/src/main/assets/english/shared/selection.js")
        extension.parent.mkdir(parents=True)
        extension.write_text(original.read_text().replace("common", "English"), newline="\n")
        if conflict == "extension":
            extension.write_text("conflicting change\n")
        if conflict == "source":
            app.write_text("custom\n")
        sync.git("add", ".")
        sync.git("commit", "-qm", "fork")
        base = sync.sha("HEAD")
        if conflict:
            expected = "app.txt" if conflict == "source" else "Review English extension"
            with self.assertRaisesRegex(RuntimeError, expected):
                sync.merge("v1.6.0", target)
            self.assertEqual(sync.sha("HEAD"), base)
        else:
            candidate = sync.merge("v1.6.0", target)
            self.assertEqual(ci.read_text(), "fork\n")
            self.assertEqual(app.read_text(), "new\n")
            self.assertEqual(pin.read_text().strip(), target)
            self.assertEqual(extension.read_text(), "English\n1\n2\n3\n4\n5\nnext\n")
            self.assertEqual(sync.sha("HEAD^1"), base)
            self.assertEqual(sync.sha("HEAD^2"), target)
            self.assertEqual(sync.merge("v1.6.0", target), candidate)
