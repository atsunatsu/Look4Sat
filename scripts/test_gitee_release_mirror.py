import hashlib
import os
import tempfile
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
    return {"id": 123, "name": name, "browser_download_url": f"https://{host}/{m.REPO}/releases/download/{TAG}/{name}"}


def mocked_read(url, **kwargs):
    for name, value in ((SHASUM, f"{HASH}  {APK}\n".encode()), (BUILD_INFO, f"commit={COMMIT}\n".encode()), (APK, APK_BYTES)):
        if url.endswith(f"/{name}"):
            return value
    raise AssertionError("Unexpected read")


class FakeResponse:
    def __init__(self, status, headers, chunks):
        self.status = status
        self.headers = headers
        self.chunks = iter(chunks)

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def geturl(self):
        return "https://release-assets.githubusercontent.com/data?signature=hidden"

    def close(self):
        pass

    def getcode(self):
        return self.status

    def read(self, size):
        try:
            chunk = next(self.chunks)
        except StopIteration:
            return b""
        if isinstance(chunk, BaseException):
            raise chunk
        return chunk


    read1 = read


class FakeOpener:
    def __init__(self, responses):
        self.responses = iter(responses)
        self.requests = []

    def open(self, request, timeout):
        self.requests.append((request, timeout))
        response = next(self.responses)
        if isinstance(response, BaseException):
            raise response
        return response


class MirrorTests(unittest.TestCase):
    def setUp(self):
        sidecars = patch.object(m, "sidecar", side_effect=lambda a: mocked_read(a["browser_download_url"]))
        sidecars.start()
        self.addCleanup(sidecars.stop)
        self.gh = {"tag_name": TAG, "draft": False, "prerelease": False,
                   "assets": [entry("github.com", name) for name in (APK, SHASUM, BUILD_INFO)]}

    def test_audit_missing_apk_never_writes(self):
        ge = {"id": 33, "assets": [entry("gitee.com", SHASUM), entry("gitee.com", BUILD_INFO)]}
        with patch.object(m, "api", return_value=self.gh), patch.object(m, "tagged_commit", return_value=COMMIT), \
             patch.object(m, "gitee_release", return_value=ge), patch.object(m, "read", side_effect=mocked_read), \
             patch.object(m, "github_apk", return_value=APK_BYTES), \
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
        with patch.object(m, "api", return_value=self.gh), patch.object(m, "tagged_commit", return_value=COMMIT), \
             patch.object(m, "gitee_release", return_value=None), patch.object(m, "read", side_effect=mocked_read), \
             patch.object(m, "github_apk", return_value=b"wrong apk bytes"), \
             patch.object(m, "create_release") as create:
            with self.assertRaisesRegex(m.MirrorError, "failed its signed-release checksum"):
                m.mirror(TAG, False)
            create.assert_not_called()

    def test_download_resumes_after_midstream_timeout(self):
        url = f"https://github.com/{m.REPO}/releases/download/{TAG}/{APK}"
        opener = FakeOpener([
            FakeResponse(200, {"Content-Length": "10"}, [b"abcd", TimeoutError("read timeout")]),
            FakeResponse(206, {"Content-Range": "bytes 4-9/10", "Content-Length": "6"},
                         [b"efgh", b"ij"]),
        ])
        with patch.object(m, "OPENER", opener), patch.object(m.time, "sleep"):
            self.assertEqual(m.download(url), b"abcdefghij")
        self.assertEqual(opener.requests[1][0].get_header("Range"), "bytes=4-")
        self.assertEqual([timeout for _, timeout in opener.requests], [300, 300])

    def test_download_restarts_when_server_ignores_range(self):
        url = f"https://github.com/{m.REPO}/releases/download/{TAG}/{APK}"
        opener = FakeOpener([
            FakeResponse(200, {"Content-Length": "6"}, [b"abc", TimeoutError("read timeout")]),
            FakeResponse(200, {"Content-Length": "6"}, [b"abcdef"]),
        ])
        with patch.object(m, "OPENER", opener), patch.object(m.time, "sleep"):
            self.assertEqual(m.download(url), b"abcdef")
        self.assertEqual(opener.requests[1][0].get_header("Range"), "bytes=3-")

    def test_short_ranges_preserve_sub_block_progress(self):
        opener = FakeOpener([
            FakeResponse(206, {"Content-Range": "bytes 0-5/6"}, [b"ab", TimeoutError()]),
            FakeResponse(206, {"Content-Range": "bytes 2-5/6"}, [b"cdef"]),
        ])
        with patch.dict(os.environ, clear=True), patch.object(m, "ASSET_OPENER", opener), patch.object(m.time, "sleep"):
            self.assertEqual(m.github_apk(123, 6, HASH), b"abcdef")
        self.assertEqual([r.get_header("Range") for r, _ in opener.requests], ["bytes=0-5", "bytes=2-5"])

        first, resumed = [r for r, _ in opener.requests]
        self.assertEqual(first.full_url, f"{m.GH}/releases/assets/123")
        self.assertEqual(first.get_header("Accept"), "application/octet-stream")
        self.assertFalse(first.has_header("Authorization"))
        self.assertEqual(m.urlsplit(resumed.full_url).hostname, "release-assets.githubusercontent.com")

    def test_expired_cdn_url_refreshes_from_api_without_reset(self):
        opener = FakeOpener([
            FakeResponse(206, {"Content-Range": "bytes 0-5/6"}, [b"ab", TimeoutError()]),
            m.HTTPError("https://release-assets.githubusercontent.com/", 403, "", {}, None),
            FakeResponse(206, {"Content-Range": "bytes 2-5/6"}, [b"cdef"]),
        ])
        with patch.object(m, "ASSET_OPENER", opener), patch.object(m.time, "sleep"):
            self.assertEqual(m.ranged_apk(123, 6), b"abcdef")
        self.assertEqual(opener.requests[-1][0].full_url, m.asset_url(123))
        self.assertEqual(opener.requests[-1][0].get_header("Range"), "bytes=2-5")

    def test_asset_redirects_are_restricted(self):
        for url in ("https://gitee.com/", "http://release-assets.githubusercontent.com/",
                    "https://github.com/", "https://release-assets.githubusercontent.com.evil.invalid/"):
            with self.assertRaises(m.MirrorError):
                m.AssetRedirects().redirect_request(Request(m.asset_url(123)), None, 302, "", {}, url)

    def test_json_is_not_an_apk(self):
        opener = FakeOpener([FakeResponse(200, {"Content-Type": "application/json"}, [])])
        with patch.object(m, "ASSET_OPENER", opener), self.assertRaisesRegex(m.MirrorError, "JSON"):
            m.ranged_apk(123, 6)

    def test_bad_ranges_are_rejected(self):
        for status, value in [(200, ""), (206, "bytes 0-4/6"), (206, "bytes 0-5/7"),
                              (206, "bytes 1-5/6"), (206, "bytes 0-5/*")]:
            opener = FakeOpener([FakeResponse(status, {"Content-Range": value}, [b"abcdef"])])
            with patch.dict(os.environ, clear=True), patch.object(m, "ASSET_OPENER", opener), self.assertRaises(m.MirrorError):
                m.github_apk(123, 6, HASH)

    def test_reconcile_staged_apk_only_and_verify_public_readback(self):
        self.gh["assets"][0]["size"] = len(APK_BYTES)
        ge = {"id": 33, "tag_name": TAG, "assets": [entry("gitee.com", n) for n in (SHASUM, BUILD_INFO)]}
        complete = dict(ge, assets=ge["assets"] + [entry("gitee.com", APK)])
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {
            "LOOK4SAT_STAGE_DIR": directory, "LOOK4SAT_MIRROR_TOKEN": "fixture",
        }, clear=True), patch("sys.argv", ["mirror", "--reconcile"]), patch.object(
            m, "api", side_effect=[[self.gh], self.gh] * 2
        ), patch.object(m, "gitee_release", side_effect=[ge, ge, ge, ge, complete]), patch.object(
            m, "tagged_commit", return_value=COMMIT
        ), patch.object(m, "read", side_effect=mocked_read), patch.object(
            m, "download", return_value=APK_BYTES
        ) as public, patch.object(m, "upload") as upload:
            staged = Path(directory, HASH + ".apk")
            staged.write_bytes(b"x" * len(APK_BYTES))
            self.assertEqual(m.main(), 1)
            upload.assert_not_called()
            staged.write_bytes(APK_BYTES)
            self.assertEqual(m.main(), 0)
            upload.assert_called_once_with(33, TAG, APK, APK_BYTES, "fixture")
            public.assert_called_once_with(entry("gitee.com", APK)["browser_download_url"])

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
