import hashlib
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch
from urllib.request import Request

spec = importlib.util.spec_from_file_location("mirror", Path(__file__).with_name("gitee_release_mirror.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
TAG = "v4.4.8-ba7opf.23.10"
APK = f"Look4Sat-{TAG[1:]}.apk"
SHASUM = APK + ".sha256"
BUILD_INFO = APK + ".build-info.txt"
APK_BYTES = b"signed-apk-fixture"
COMMIT = "a" * 40
HASH = hashlib.sha256(APK_BYTES).hexdigest()


def entry(host, name):
    return {"name": name, "browser_download_url": f"https://{host}/{m.REPO}/releases/download/{TAG}/{name}"}


def mocked_read(url, **kwargs):
    for name, value in ((SHASUM, f"{HASH}  {APK}\n".encode()), (BUILD_INFO, f"commit={COMMIT}\n".encode()), (APK, APK_BYTES)):
        if url.endswith(f"/{name}"):
            return value
    raise AssertionError("Unexpected read")


class MirrorTests(unittest.TestCase):
    def setUp(self):
        self.gh = {"tag_name": TAG, "draft": False, "prerelease": False,
                   "assets": [entry("github.com", name) for name in (APK, SHASUM, BUILD_INFO)]}

    def test_audit_missing_apk_never_writes(self):
        ge = {"id": 33, "assets": [entry("gitee.com", SHASUM), entry("gitee.com", BUILD_INFO)]}
        with patch.object(m, "api", return_value=self.gh), patch.object(m, "tagged_commit", return_value=COMMIT), \
             patch.object(m, "gitee_release", return_value=ge), patch.object(m, "read", side_effect=mocked_read), \
             patch.object(m, "upload") as upload, patch.object(m, "create_release") as create:
            self.assertEqual(m.mirror(TAG, True), 0)
            upload.assert_not_called()
            create.assert_not_called()

    def test_reused_upload_after_ambiguous_timeout(self):
        absent = {"id": 33, "assets": []}
        added = {"id": 33, "assets": [entry("gitee.com", APK)]}
        with patch.object(m, "gitee_release", side_effect=[absent, added]), \
             patch.object(m, "api", side_effect=TimeoutError) as upload, patch.object(m.time, "sleep"):
            self.assertEqual(m.upload(33, TAG, APK, APK_BYTES, "test-value"), added["assets"][0])
            self.assertEqual(upload.call_count, 1)

    def test_mismatched_tags_do_not_upload(self):
        with patch.object(m, "api", return_value=self.gh), patch.object(m, "tagged_commit", return_value="b" * 40), \
             patch.object(m, "read", side_effect=mocked_read), patch.object(m, "upload") as upload:
            with self.assertRaisesRegex(m.MirrorError, "tags must both match"):
                m.mirror(TAG, False)
            upload.assert_not_called()

    def test_wrong_source_hash_does_not_upload(self):
        def wrong_apk(url, **kwargs):
            return b"wrong apk bytes" if url.endswith(".apk") else mocked_read(url, **kwargs)
        with patch.object(m, "api", return_value=self.gh), patch.object(m, "tagged_commit", return_value=COMMIT), \
             patch.object(m, "gitee_release", return_value=None), patch.object(m, "read", side_effect=wrong_apk), \
             patch.object(m, "create_release") as create:
            with self.assertRaisesRegex(m.MirrorError, "failed its signed-release checksum"):
                m.mirror(TAG, False)
            create.assert_not_called()

    def test_token_never_redirects(self):
        req = Request("https://gitee.com/api/v5/test", headers={"Authorization": "Bearer mock"})
        with self.assertRaisesRegex(m.MirrorError, "must not redirect"):
            m.Redirects().redirect_request(req, None, 302, "redirect", {}, "https://github.com/")

    def test_reconcile_ignores_historical_and_prerelease(self):
        newer_tag = "v4.4.8-ba7opf.23.11"
        records = [dict(self.gh, tag_name=newer_tag), self.gh,
                   dict(self.gh, tag_name="v4.4.8-ba7opf.23.9"),
                   dict(self.gh, tag_name="v4.4.8-ba7opf.23.12", prerelease=True)]
        with patch.object(m, "api", return_value=records), patch.object(m, "gitee_release", return_value=None), \
             patch.object(m, "mirror", return_value=0) as repair:
            self.assertEqual(m.reconcile(), 0)
            self.assertEqual([call.args for call in repair.call_args_list], [(newer_tag, False), (TAG, False)])


if __name__ == "__main__":
    unittest.main()
