import os
from pathlib import Path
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
        self.assertIn("schedule", workflow["on"])
        steps = workflow["jobs"]["sync"]["steps"]
        self.assertIn("gh run watch", steps[-2]["run"])
        self.assertIn("--exit-status", steps[-2]["run"])
        self.assertIn('expected_commit="$SHA"', steps[-1]["run"])

    def test_merge_in_disposable_clone_keeps_workflows_and_blocks_source_conflicts(self):
        for conflict in (True, False):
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
        app = Path("app.txt")
        app.write_text("old\n")
        sync.git("add", ".")
        sync.git("commit", "-qm", "base")
        sync.git("switch", "-qc", "upstream")
        ci.write_text("upstream\n")
        app.write_text("new\n")
        sync.git("commit", "-qam", "release")
        target = sync.sha("HEAD")
        sync.git("switch", "-q", "main")
        ci.write_text("fork\n")
        script.write_text("local\n")
        if conflict:
            app.write_text("custom\n")
        sync.git("add", ".")
        sync.git("commit", "-qm", "fork")
        base = sync.sha("HEAD")
        if conflict:
            with self.assertRaisesRegex(RuntimeError, "app.txt"):
                sync.merge("v1.6.0", target)
            self.assertEqual(sync.sha("HEAD"), base)
        else:
            candidate = sync.merge("v1.6.0", target)
            self.assertEqual(ci.read_text(), "fork\n")
            self.assertEqual(app.read_text(), "new\n")
            self.assertEqual(sync.sha("HEAD^1"), base)
            self.assertEqual(sync.sha("HEAD^2"), target)
            self.assertEqual(sync.merge("v1.6.0", target), candidate)
