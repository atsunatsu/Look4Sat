"""Copy an official signed Look4Sat release to a verified public CNB mirror."""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

SOURCE = "atsunatsu/Look4Sat"
API = "https://api.cnb.cool"
TAG = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+-ba7opf\.[0-9]+(?:\.[0-9]+)?")
PIN = ("v4.4.8-ba7opf.23.10", "1ece9f0f57ca0ff7326cbbce0194ce91abe15b6a",
       10940223, "1728e3e678cf64c9e3b97e148e068e6b5cddcbc481c4afe30ee9c40b6aac1a01")
GITHUB = ("api.github.com", "github.com", "release-assets.githubusercontent.com",
          "objects.githubusercontent.com", "github-releases.githubusercontent.com")
STORAGE = ("cnb.cool", ".cnb.cool", ".myqcloud.com", ".cnbstatic.com")


class Blocked(Exception):
    pass


class MissingTag(Blocked):
    pass


def require(condition, reason):
    if not condition:
        raise Blocked(reason)


def check_url(url, allowed):
    parts = urlsplit(url)
    host = parts.hostname or ""
    require(parts.scheme == "https" and parts.port in (None, 443)
            and parts.username is None and not parts.fragment
            and any(host.endswith(h) if h.startswith(".") else host == h for h in allowed),
            "unexpected origin")


class Redirects(HTTPRedirectHandler):
    def __init__(self, allowed):
        self.allowed = allowed

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        require(req.get_method() == "GET" and not req.has_header("Authorization"),
                "refusing authenticated or write redirect")
        check_url(newurl, self.allowed)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def request(url, allowed, limit=2**21, *, method="GET", data=None, token=None):
    check_url(url, allowed)
    headers = {"User-Agent": "Look4Sat-CNB", "Accept-Encoding": "identity"}
    if token:
        check_url(url, ("api.cnb.cool",))
        headers.update(Authorization=f"Bearer {token}", Accept="application/vnd.cnb.api+json")
    if isinstance(data, dict):
        headers["Content-Type"] = "application/json"
        data = json.dumps(data).encode()
    elif data is not None:
        headers["Content-Type"] = "application/octet-stream"
    req = Request(url, data=data, method=method, headers=headers)
    with build_opener(Redirects(allowed)).open(req, timeout=90) as response:
        require(response.status in ((200,) if method == "GET" else (200, 201, 204)),
                "unexpected HTTP status")
        body = response.read(limit + 1)
        require(len(body) <= limit, "response too large")
        return body


def revision(host, repo, tag):
    ref = "refs/tags/" + tag
    output = subprocess.run(
        ["git", "-c", "http.followRedirects=false", "ls-remote", "--tags",
         f"https://{host}/{repo}.git", ref, ref + "^{}"],
        check=True, capture_output=True, text=True, timeout=30,
        env={**{k: v for k, v in os.environ.items() if k.lower() in
                ("path", "https_proxy", "no_proxy", "ssl_cert_file")}, "GIT_TERMINAL_PROMPT": "0",
             "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": "/dev/null"},
    ).stdout
    refs = dict(line.split()[::-1] for line in output.splitlines())
    commit = refs.get(ref + "^{}", refs.get(ref, ""))
    if not commit:
        raise MissingTag("missing public tag")
    require(re.fullmatch("[0-9a-f]{40}", commit), "invalid tag commit")
    return commit


def digest(data):
    return hashlib.sha256(data).hexdigest()


def source(tag):
    require(TAG.fullmatch(tag), "invalid release tag")
    release = json.loads(request(f"https://api.github.com/repos/{SOURCE}/releases/tags/{tag}", GITHUB))
    require(release["tag_name"] == tag and release["draft"] is False
            and release["prerelease"] is False, "not an official release")
    commit = revision("github.com", SOURCE, tag)
    apk = f"Look4Sat-{tag[1:]}.apk"
    files = {}
    for name in (apk + ".sha256", apk + ".build-info.txt", apk):
        entries = [a for a in release["assets"] if a["name"] == name]
        require(len(entries) == 1, "missing or ambiguous GitHub asset")
        entry = entries[0]
        url = f"https://github.com/{SOURCE}/releases/download/{tag}/{name}"
        size = entry["size"]
        require(entry["state"] == "uploaded" and entry["browser_download_url"] == url
                and 0 < size <= (100 * 2**20 if name == apk else 65536), "invalid GitHub asset")
        data = request(url, GITHUB, size)
        require(len(data) == size and entry["digest"] == "sha256:" + digest(data),
                "GitHub asset digest or size mismatch")
        files[name] = data
    checksum = digest(files[apk])
    require(files[apk + ".sha256"].decode().rstrip("\r\n") == f"{checksum}  {apk}",
            "checksum file mismatch")
    lines = files[apk + ".build-info.txt"].decode().splitlines()
    info = dict(line.split("=", 1) for line in lines)
    expected = dict(repository=SOURCE, ref="refs/heads/main", commit=commit,
                    version=tag[1:], apk=apk, sha256=checksum)
    require(len(lines) == len(info) and expected.items() <= info.items(), "build metadata mismatch")
    if tag == PIN[0]:
        require((commit, len(files[apk]), checksum) == PIN[1:], "23.10 pin mismatch")
    print(f"Verified GitHub {tag} commit={commit} bytes={len(files[apk])} sha256={checksum}", flush=True)
    return commit, files, release


class Mirror:
    def __init__(self, slug, token, tag):
        require(slug == "atsunatsu/Look4Sat" and token and TAG.fullmatch(tag),
                "invalid CNB configuration or tag")
        self.slug, self.token, self.tag = slug, token, tag
        self.root = f"{API}/{slug}"
        self.public = f"https://cnb.cool/{slug}/-/releases"

    def api(self, path, method="GET", data=None):
        if method == "GET":
            operation = "read release"
        elif path == "/-/releases":
            operation = "create release"
        elif path.endswith("/asset-upload-url"):
            operation = "request upload"
        else:
            operation = "confirm upload"
        try:
            body = request(self.root + path, ("api.cnb.cool",), method=method,
                           data=data, token=self.token)
        except HTTPError as error:
            if method == "GET" and error.code == 404:
                raise
            # Never log the request URL (confirmation token), headers or error body.
            raise Blocked(f"CNB {operation} HTTP {error.code}") from None
        return json.loads(body) if body else None

    def destination(self, commit, wait=False):
        # The exact approved URL is pinned in __init__. Anonymous git ls-remote
        # with redirects disabled proves public access without repo-basic-info:r.
        for attempt in range(11):
            try:
                target = revision("cnb.cool", self.slug, self.tag)
            except MissingTag:
                if not wait or attempt == 10:
                    raise
                print("Waiting for public CNB tag sync", flush=True)
                time.sleep(30)
                continue
            require(target == commit, "CNB tag mismatch")
            print(f"Verified public CNB tag {self.tag} commit={target}", flush=True)
            return

    def lookup(self):
        try:
            release = self.api("/-/releases/tags/" + self.tag)
        except HTTPError as error:
            if error.code == 404:
                return None
            raise
        require(release["tag_name"] == self.tag and release["draft"] is False
                and release["prerelease"] is False and re.fullmatch(r"[A-Za-z0-9_-]+", release["id"]),
                "unexpected CNB release")
        return release

    def verify(self, name, data):
        url = f"{self.public}/download/{self.tag}/{name}"
        for delay in (0, 2, 5, 10):
            time.sleep(delay)
            try:
                actual = request(url, STORAGE, len(data))
            except HTTPError as error:
                if error.code != 404 or delay == 10:
                    raise
                continue
            require(actual == data, "anonymous CNB content differs")
            break
        print(f"Verified anonymous {url} bytes={len(data)} sha256={digest(data)}", flush=True)

    def upload(self, rid, name, data):
        base = f"/-/releases/{rid}"
        ticket = self.api(base + "/asset-upload-url", "POST",
                          dict(asset_name=name, size=len(data), ttl=0, overwrite=False))
        verify = ticket["verify_url"]
        prefix = self.root + base + "/asset-upload-confirmation/"
        require(verify.startswith(prefix) and not any(x in verify.lower() for x in ("..", "%2e", "#")),
                "unexpected upload confirmation URL")
        request(ticket["upload_url"], STORAGE, method="PUT", data=data)
        self.api(verify[len(self.root):], "POST")

    def publish(self, commit, files, release):
        self.destination(commit, wait=True)
        current = self.lookup()
        if current is None:
            current = self.api("/-/releases", "POST", dict(
                tag_name=self.tag, target_commitish=commit, name=release["name"] or self.tag,
                body=release["body"] or "", draft=False, prerelease=False, make_latest="false"))
        rid = current["id"]
        present = self.inventory(rid)
        for name in files.keys() & present:
            self.verify(name, files[name])
        for name, data in files.items():
            if name in present:
                continue
            if name not in self.inventory(rid):
                print(f"Adding missing CNB attachment {name}", flush=True)
                self.upload(rid, name, data)
            self.verify(name, data)
        require(files.keys() <= self.inventory(rid), "CNB attachments incomplete")
        self.destination(commit)
        print(f"CNB verified {self.public}/tag/{self.tag}")

    def inventory(self, rid):
        release = self.lookup()
        require(release and release["id"] == rid, "CNB release changed")
        names = [a["name"] for a in release["assets"] or []]
        require(len(names) == len(set(names)), "duplicate CNB assets")
        return set(names)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True)
    parser.add_argument("--source-only", action="store_true")
    args = parser.parse_args()
    try:
        result = source(args.tag)
        if not args.source_only:
            mirror = Mirror(os.environ["CNB_REPOSITORY"], os.environ["CNB_RELEASE_TOKEN"], args.tag)
            mirror.publish(*result)
        return 0
    except Blocked as error:
        print(f"Stopped: {error}", file=sys.stderr)
        return 1
    except HTTPError as error:
        print(f"HTTP {error.code} on {urlsplit(error.url).hostname}", file=sys.stderr)
        return 1
    except Exception as error:
        print(type(error).__name__, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
