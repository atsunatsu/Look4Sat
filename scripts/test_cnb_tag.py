import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import cnb_tag as c


class TagTests(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.src = Path(temp.name) / "src"
        self.dst = Path(temp.name) / "cnb.git"
        self.tag = "v4.4.8-ba7opf.24.0"
        self.ref = "refs/tags/" + self.tag
        self.git("init", self.src)
        self.git("init", "--bare", self.dst)
        self.git("-C", self.src, "-c", "user.name=unit", "-c", "user.email=a@example.invalid",
                 "commit", "--allow-empty", "-m", "release")
        self.sha = self.git("-C", self.src, "rev-parse", "HEAD")
        self.git("-C", self.src, "tag", "unrelated")
        for obj, name, value in [(c, "GITHUB_GIT", str(self.src)), (c, "CNB_GIT", str(self.dst))]:
            p = patch.object(obj, name, value)
            p.start()
            self.addCleanup(p.stop)
        p = patch.dict(os.environ, {"CNB_GIT_WRITE_TOKEN": "fixture"})
        p.start()
        self.addCleanup(p.stop)

    def git(self, *args):
        return subprocess.check_output(["git", *args], stderr=subprocess.DEVNULL, text=True).strip()

    def test_lightweight_idempotent_without_token(self):
        self.git("-C", self.src, "tag", self.tag)
        c.sync(self.tag, self.sha)
        with patch.dict(os.environ, {"CNB_GIT_WRITE_TOKEN": ""}):
            c.sync(self.tag, self.sha)
        self.assertEqual(self.git("-C", self.dst, "show-ref"), self.sha + " " + self.ref)

    def test_annotated_preserved(self):
        self.git("-C", self.src, "-c", "user.name=unit", "-c", "user.email=a@example.invalid",
                 "tag", "-a", self.tag, "-m", "signed release fixture")
        c.sync(self.tag, self.sha)
        self.assertEqual(self.git("-C", self.dst, "rev-parse", self.ref),
                         self.git("-C", self.src, "rev-parse", self.ref))
        self.assertEqual(self.git("-C", self.dst, "rev-parse", self.ref + "^{}"), self.sha)

    def test_immutable_conflict(self):
        self.git("-C", self.src, "tag", self.tag)
        c.sync(self.tag, self.sha)
        with self.assertRaisesRegex(c.Blocked, "conflicts"):
            c.sync(self.tag, "1" * 40)
        self.assertEqual(self.git("-C", self.dst, "show-ref"), self.sha + " " + self.ref)

    def test_missing_token_changed_source_and_unreadable_remote(self):
        self.git("-C", self.src, "tag", self.tag)
        with patch.dict(os.environ, {"CNB_GIT_WRITE_TOKEN": ""}), self.assertRaisesRegex(c.Blocked, "missing CNB_GIT"):
            c.sync(self.tag, self.sha)
        with self.assertRaisesRegex(c.Blocked, "changed after verification"):
            c.sync(self.tag, "1" * 40)
        with patch.object(c, "CNB_GIT", str(self.dst / "absent")), self.assertRaisesRegex(c.Blocked, "cannot read"):
            c.sync(self.tag, self.sha)
        self.assertEqual(self.git("-C", self.dst, "for-each-ref"), "")

    def test_public_visibility_lag_rechecks_only_reads(self):
        self.git("-C", self.src, "tag", self.tag)
        with patch.object(c, "target", side_effect=[None, None, self.sha]) as reads, patch.object(c.time, "sleep") as wait:
            c.sync(self.tag, self.sha)
        self.assertEqual(reads.call_count, 3)
        wait.assert_called_once_with(1)
        self.assertEqual(self.git("-C", self.dst, "show-ref"), self.sha + " " + self.ref)

    def test_workflow_command(self):
        self.git("-C", self.src, "tag", self.tag)
        with patch("sys.argv", ["scripts/cnb_tag.py", "--tag", self.tag]), patch.object(
                c, "source", return_value=(self.sha, {}, {})) as verified:
            self.assertEqual(c.main(), 0)
            verified.assert_called_once_with(self.tag)
        self.assertEqual(self.git("-C", self.dst, "show-ref"), self.sha + " " + self.ref)
