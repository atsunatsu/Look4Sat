"""Anonymous Linux/Gitee Go transport probe. Never import runner credentials."""
import json
import signal
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from gitee_release_mirror import GH, REPO, asset_index, check_url

TAG = "v4.4.8-ba7opf.23.10"
APK = f"Look4Sat-{TAG[1:]}.apk"
START = 1024 * 1024
COUNT = 32768


class ManualRedirects(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def expired(*_):
    raise TimeoutError()


def fetch(url, total=None):
    headers = {"User-Agent": "Look4Sat-Probe", "Accept-Encoding": "identity"}
    if total:
        headers.update(Accept="application/octet-stream",
                       Range=f"bytes={START}-{START + COUNT - 1}")
    signal.alarm(15)
    try:
        for _ in range(5):
            check_url(url)
            host = urlsplit(url).hostname
            data = bytearray()
            status = 0
            try:
                try:
                    reply = build_opener(ManualRedirects()).open(Request(url, headers=headers), timeout=8)
                except HTTPError as exc:
                    reply = exc
                with reply as response:
                    status = response.status
                    if status in (301, 302, 303, 307, 308):
                        url = urljoin(url, response.headers["Location"])
                        continue
                    if total:
                        if "json" in response.headers.get("Content-Type", "").lower():
                            print("JSON")
                            return None
                        expected = f"bytes {START}-{START + COUNT - 1}/{total}"
                        if status != 206 or response.headers.get("Content-Range") != expected:
                            print("InvalidRange")
                            return None
                        if response.headers.get("Content-Length", str(COUNT)) != str(COUNT):
                            print("InvalidLength")
                            return None
                    elif status != 200:
                        return None
                    limit = COUNT if total else 131072
                    while len(data) < limit:
                        chunk = response.read1(min(8192, limit - len(data)))
                        if not chunk:
                            break
                        data.extend(chunk)
                    if total and len(data) != COUNT:
                        print("ShortRead")
                        return None
                    return bytes(data)
            finally:
                print(host, status, len(data), flush=True)
    except Exception as exc:
        print(type(exc.reason if isinstance(exc, URLError) else exc).__name__, flush=True)
        return None
    finally:
        signal.alarm(0)


def main():
    signal.signal(signal.SIGALRM, expired)
    try:
        raw = fetch(f"{GH}/releases/tags/{TAG}")
        if not raw:
            return 1
        release = json.loads(raw)
        asset = asset_index(release)[APK]
        url = f"https://github.com/{REPO}/releases/download/{TAG}/{APK}"
        if release["tag_name"] != TAG or asset["browser_download_url"] != url:
            return 1
        size = int(asset["size"])
        if size < START + COUNT:
            return 1
        print("offset", START)
        direct = fetch(url, size)
        api = fetch(f"{GH}/releases/assets/{int(asset['id'])}", size)
        return int(not direct or direct != api)
    except Exception as exc:
        print(type(exc).__name__)
        return 1


if __name__ == "__main__":
    sys.exit(main())
