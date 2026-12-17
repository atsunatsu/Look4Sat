import io
import json
import os
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request

import cnb_release as c

TAG = "v4.4.8-ba7opf.23.11"
APK = "Look4Sat-" + TAG[1:] + ".apk"
SLUG = "atsunatsu/Look4Sat"
SHA = "a" * 40
TOKEN = "fake-test-only"
ROOT = c.API + "/" + SLUG
PUBLIC = "https://cnb.cool/" + SLUG
BASE = ROOT + "/-/releases/71"
BINARY = b"signed fixture"
HASH = c.digest(BINARY)
INFO = (f"repository={c.SOURCE}\nref=refs/heads/main\ncommit={SHA}\n"
        f"version={TAG[1:]}\napk={APK}\nsha256={HASH}\n").encode()
FILES = {APK: BINARY, APK + ".sha256": f"{HASH}  {APK}\n".encode(), APK + ".build-info.txt": INFO}


class MirrorTests(unittest.TestCase):
    def setUp(self):
        self.saved = {}
        self.writes = []
        self.found = False
        self.denied = None
        self.bad_confirm = False
        self.assets = [
            dict(name=n, state="uploaded", size=len(b), digest="sha256:" + c.digest(b),
                 browser_download_url=f"https://github.com/{c.SOURCE}/releases/download/{TAG}/{n}")
            for n, b in FILES.items()
        ]
        self.source = dict(name=TAG, body="", tag_name=TAG, draft=False, prerelease=False,
                           assets=self.assets)
        self.dest_commit = SHA

    def transport(self, url, allowed, limit=None, *, method="GET", data=None, token=None):
        c.check_url(url, allowed)
        self.assertEqual(token, TOKEN if url.startswith(ROOT) else None)
        if self.denied and self.denied in url:
            raise HTTPError(url, 403, "sensitive error", {}, None)
        if method != "GET":
            self.writes.append((method, url))
        if url == f"https://api.github.com/repos/{c.SOURCE}/releases/tags/{TAG}":
            return json.dumps(self.source).encode()
        if url.startswith("https://github.com/"):
            return FILES[url.split("/")[-1]]
        if url.startswith(PUBLIC + "/-/releases/download/" + TAG + "/"):
            return self.saved[url.split("/")[-1]]
        if url == ROOT:
            raise AssertionError("extra repository scope required")
        if url == ROOT + "/-/releases":
            self.assertFalse(self.found)
            self.assertEqual((data["tag_name"], data["target_commitish"]), (TAG, SHA))
            self.found = True
            return b'{"id":"71"}'
        if url == ROOT + "/-/releases/tags/" + TAG:
            if not self.found:
                raise HTTPError(url, 404, "missing", {}, None)
            return json.dumps(dict(id="71", tag_name=TAG, draft=False, prerelease=False,
                                   assets=[dict(name=n) for n in self.saved])).encode()
        if url == BASE + "/asset-upload-url":
            self.assertIs(data["overwrite"], False)
            self.pending = data["asset_name"]
            self.assertNotIn(self.pending, self.saved)
            verify = BASE + "/asset-upload-confirmation/temporary/" + self.pending
            return json.dumps(dict(upload_url="https://store.myqcloud.com/test",
                                   verify_url="https://bad.invalid/" if self.bad_confirm else verify)).encode()
        if url == "https://store.myqcloud.com/test":
            self.assertEqual(method, "PUT")
            self.body = data
            return b""
        if url == BASE + "/asset-upload-confirmation/temporary/" + self.pending:
            self.saved[self.pending] = self.body
            return b""
        raise AssertionError("unexpected request")

    def invoke(self, tag=TAG):
        with patch.dict(os.environ, {"CNB_REPOSITORY": SLUG, "CNB_RELEASE_TOKEN": TOKEN}), \
                patch("sys.argv", ["cnb_release.py", "--tag", tag]), \
                patch.object(c, "revision", side_effect=lambda h, *_: SHA if h == "github.com" else self.dest_commit), \
                patch.object(c, "request", side_effect=self.transport):
            return c.main()

    def test_create_then_repeat_without_writes(self):
        self.assertEqual(self.invoke(), 0)
        self.assertEqual(self.saved, FILES)
        self.writes.clear()
        self.assertEqual(self.invoke(), 0)
        self.assertFalse(self.writes)

    def test_partial_release_only_fills_missing_apk(self):
        self.found = True
        self.saved = {k: v for k, v in FILES.items() if k != APK}
        self.assertEqual(self.invoke(), 0)
        self.assertEqual(len(self.writes), 3)
        self.assertEqual(self.saved, FILES)

    def test_existing_conflict_stops_before_writing(self):
        self.found = True
        self.saved[APK] = b"different"
        self.assertEqual(self.invoke(), 1)
        self.assertFalse(self.writes)

    def test_bad_hash(self):
        self.assets[0]["digest"] = "sha256:" + "0" * 64
        self.assertEqual(self.invoke(), 1)
        self.assertFalse(self.writes)

    def test_wrong_tag_or_prerelease(self):
        self.assertEqual(self.invoke("../main"), 1)
        self.source["tag_name"] = "other"
        self.assertEqual(self.invoke(), 1)
        self.source.update(tag_name=TAG, prerelease=True)
        self.assertEqual(self.invoke(), 1)
        self.assertFalse(self.writes)

    def test_destination_checks(self):
        self.dest_commit = "b" * 40
        self.assertEqual(self.invoke(), 1)
        self.dest_commit = None
        self.assertEqual(self.invoke(), 1)
        self.assertFalse(self.writes)

    def test_permission_denied_is_not_a_missing_release(self):
        self.denied = "/-/releases/tags/"
        with patch("sys.stderr", new_callable=io.StringIO) as log:
            self.assertEqual(self.invoke(), 1)
            self.assertEqual(log.getvalue().strip(), "Stopped: CNB read release HTTP 403")
        self.assertFalse(self.writes)

    def test_confirmation_failure_redacts_url_and_error(self):
        self.denied = "/asset-upload-confirmation/"
        with patch("sys.stderr", new_callable=io.StringIO) as log:
            self.assertEqual(self.invoke(), 1)
            self.assertEqual(log.getvalue().strip(), "Stopped: CNB confirm upload HTTP 403")
        self.assertFalse(self.saved)

    def test_untrusted_confirmation_never_receives_token(self):
        self.found = self.bad_confirm = True
        self.assertEqual(self.invoke(), 1)
        self.assertEqual(self.writes, [("POST", BASE + "/asset-upload-url")])

    def test_wrong_owner_is_rejected(self):
        with self.assertRaises(c.Blocked):
            c.Mirror("other/Look4Sat", TOKEN, TAG)

    def test_no_bearer_redirect(self):
        req = Request(ROOT, headers={"Authorization": "Bearer fixture"})
        with self.assertRaises(c.Blocked):
            c.Redirects(c.STORAGE).redirect_request(req, None, 302, "", {}, PUBLIC)


if __name__ == "__main__":
    unittest.main()
