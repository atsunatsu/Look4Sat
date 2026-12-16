#!/usr/bin/env python3
"""Mirror the existing signed Look4Sat GitHub release from a Gitee runner."""

import argparse
import hashlib
import json
import os
import re
import secrets
import subprocess
import time
from http.client import IncompleteRead
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

REPO = "atsunatsu/Look4Sat"
GH = f"https://api.github.com/repos/{REPO}"
GE = f"https://gitee.com/api/v5/repos/{REPO}"
TAG_RE = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+-ba7opf\.[0-9]+(?:\.[0-9]+)?")
HOSTS = {
    "api.github.com",
    "github.com",
    "release-assets.githubusercontent.com",
    "objects.githubusercontent.com",
    "github-releases.githubusercontent.com",
    "gitee.com",
    "foruda.gitee.com",
    "giteeusercontent.com",
    "files.gitee.com",
}
MAX_BYTES = 100 * 1024 * 1024


class MirrorError(RuntimeError):
    pass


def check_url(url):
    parsed = urlsplit(url)
    if (
        parsed.scheme != "https"
        or parsed.hostname not in HOSTS
        or parsed.username
        or parsed.password
        or parsed.port not in (None, 443)
    ):
        raise MirrorError("Unexpected download origin")


class Redirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if req.has_header("Authorization"):
            raise MirrorError("Authenticated requests must not redirect")
        check_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


OPENER = build_opener(Redirects())


def read(url, token=None, payload=None, content_type=None, timeout=35):
    check_url(url)
    headers = {"User-Agent": "Look4Sat-Release-Mirror/1"}
    if token:
        if urlsplit(url).hostname != "gitee.com":
            raise MirrorError("Gitee credential cannot be sent to another origin")
        headers["Authorization"] = f"Bearer {token}"
    if content_type:
        headers["Content-Type"] = content_type
    with OPENER.open(
        Request(url, data=payload, headers=headers), timeout=timeout
    ) as response:
        data = response.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise MirrorError("Release asset exceeded the size cap")
    return data


def download(url, timeout=300, attempts=5):
    """Download a release asset with bounded retries and HTTP Range resume."""
    check_url(url)
    partial = bytearray()
    expected_total = None
    last_error = "unknown network error"

    for attempt in range(1, attempts + 1):
        headers = {
            "User-Agent": "Look4Sat-Release-Mirror/1",
            "Accept-Encoding": "identity",
        }
        if partial:
            headers["Range"] = f"bytes={len(partial)}-"
        try:
            with OPENER.open(
                Request(url, headers=headers), timeout=timeout
            ) as response:
                status = response.getcode()
                content_length = response.headers.get("Content-Length")
                content_range = response.headers.get("Content-Range", "")

                if status == 206:
                    match = re.fullmatch(
                        r"bytes (\d+)-(\d+)/(\d+|\*)", content_range
                    )
                    if not match or int(match.group(1)) != len(partial):
                        raise MirrorError("Invalid range response while resuming download")
                    if match.group(3) != "*":
                        expected_total = int(match.group(3))
                    elif content_length is not None:
                        expected_total = len(partial) + int(content_length)
                elif status == 200:
                    if partial:
                        print(
                            "Download server ignored Range; restarting from byte 0",
                            flush=True,
                        )
                        partial.clear()
                    expected_total = (
                        int(content_length) if content_length is not None else None
                    )
                else:
                    raise MirrorError(
                        f"Unexpected asset download HTTP status: {status}"
                    )

                if content_length is not None and int(content_length) > MAX_BYTES:
                    raise MirrorError("Release asset exceeded the size cap")
                if expected_total is not None and expected_total > MAX_BYTES:
                    raise MirrorError("Release asset exceeded the size cap")

                while True:
                    chunk = response.read(256 * 1024)
                    if not chunk:
                        break
                    if len(partial) + len(chunk) > MAX_BYTES:
                        raise MirrorError("Release asset exceeded the size cap")
                    partial.extend(chunk)

                if expected_total is not None and len(partial) != expected_total:
                    raise TimeoutError(
                        f"incomplete response ({len(partial)}/{expected_total} bytes)"
                    )
                if not partial:
                    raise MirrorError("GitHub returned an empty release asset")
                return bytes(partial)

        except HTTPError as exc:
            if exc.code == 416 and partial:
                match = re.fullmatch(
                    r"bytes \*/(\d+)", exc.headers.get("Content-Range", "")
                )
                if match and int(match.group(1)) == len(partial):
                    return bytes(partial)
                partial.clear()
                last_error = "server rejected the resume range; restarting"
            elif exc.code in (408, 409, 425, 429) or 500 <= exc.code < 600:
                last_error = f"HTTP {exc.code}"
            else:
                raise MirrorError(
                    f"Asset download returned HTTP {exc.code}"
                ) from None
        except IncompleteRead as exc:
            if exc.partial:
                if len(partial) + len(exc.partial) > MAX_BYTES:
                    raise MirrorError("Release asset exceeded the size cap")
                partial.extend(exc.partial)
            last_error = "connection closed before download completed"
        except (TimeoutError, URLError, OSError) as exc:
            last_error = type(exc).__name__

        if attempt < attempts:
            print(
                f"Asset download attempt {attempt}/{attempts} interrupted at "
                f"{len(partial)} bytes ({last_error}); retrying",
                flush=True,
            )
            time.sleep(min(5 * attempt, 30))

    raise MirrorError(
        f"Asset download failed after {attempts} attempts at "
        f"{len(partial)} bytes ({last_error})"
    )


ASSET_HOSTS = {
    "api.github.com",
    "release-assets.githubusercontent.com",
    "objects.githubusercontent.com",
    "github-releases.githubusercontent.com",
}


def check_asset_origin(url):
    check_url(url)
    if urlsplit(url).hostname not in ASSET_HOSTS:
        raise MirrorError("Unexpected GitHub asset origin")


class AssetRedirects(Redirects):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        check_asset_origin(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


ASSET_OPENER = build_opener(AssetRedirects())


def asset_url(asset_id):
    if type(asset_id) is not int or asset_id <= 0:
        raise MirrorError("Invalid GitHub asset id")
    return f"{GH}/releases/assets/{asset_id}"


def open_asset(url, byte_range=None):
    check_asset_origin(url)
    headers = {
        "Accept": "application/octet-stream",
        "Accept-Encoding": "identity",
        "User-Agent": "Look4Sat-Release-Mirror/3",
    }
    if byte_range:
        headers["Range"] = byte_range
    response = ASSET_OPENER.open(Request(url, headers=headers), timeout=25)
    try:
        check_asset_origin(response.geturl())
        if "json" in response.headers.get("Content-Type", "").lower():
            raise MirrorError("GitHub asset API returned JSON")
        if response.headers.get("Content-Encoding", "identity").lower() != "identity":
            raise MirrorError("Unexpected asset encoding")
        return response
    except Exception:
        response.close()
        raise


def sidecar(asset):
    with open_asset(asset_url(asset["id"])) as response:
        if response.getcode() != 200:
            raise MirrorError("Invalid sidecar status")
        data = response.read(65537)
        if len(data) > 65536 or len(data) != asset["size"]:
            raise MirrorError("Invalid sidecar size")
        return data


def github_apk(asset_id, size, expected):
    """Use a mounted, content-addressed handoff or bounded CDN ranges."""
    if type(size) is not int or not 0 < size <= MAX_BYTES:
        raise MirrorError("Invalid GitHub asset size")
    directory = os.environ.get("LOOK4SAT_STAGE_DIR")
    if directory:
        with open(os.path.join(directory, expected + ".apk"), "rb") as staged:
            data = staged.read(size + 1)
        if len(data) != size:
            raise MirrorError("Invalid staged APK size")
        return data

    return ranged_apk(asset_id, size)


def ranged_apk(asset_id, size):
    url = origin = asset_url(asset_id)
    if type(size) is not int or not 0 < size <= MAX_BYTES:
        raise MirrorError("Invalid GitHub asset size")
    data = bytearray()
    deadline = time.monotonic() + 600
    failures = 0
    while len(data) < size:
        if time.monotonic() >= deadline:
            raise MirrorError("APK transfer budget exhausted")
        start = len(data)
        end = min(start + 512 * 1024, size) - 1
        try:
            with open_asset(url, f"bytes={start}-{end}") as response:
                # Reuse only in memory so each range need not spend an API call.
                url = response.geturl()
                host = urlsplit(url).hostname
                if response.getcode() != 206 or response.headers.get("Content-Range") != (
                    f"bytes {start}-{end}/{size}"
                ):
                    raise MirrorError("Invalid GitHub APK range")
                length = str(end - start + 1)
                if response.headers.get("Content-Length", length) != length:
                    raise MirrorError("Invalid GitHub APK range length")
                while len(data) <= end:
                    if time.monotonic() >= deadline:
                        raise MirrorError("APK transfer budget exhausted")
                    chunk = response.read1(min(16384, end + 1 - len(data)))
                    if not chunk:
                        raise TimeoutError()
                    data.extend(chunk)
                print(f"{host} 206 {len(data)}/{size}", flush=True)
        except (OSError, IncompleteRead) as exc:
            if isinstance(exc, HTTPError):
                exc.close()
                if url != origin and exc.code in (401, 403, 404, 618):
                    url = origin
                elif exc.code < 500 and exc.code not in (408, 429):
                    raise MirrorError(f"GitHub APK HTTP {exc.code}") from None
                reason = f"HTTP {exc.code}"
            else:
                reason = type(exc.reason if isinstance(exc, URLError) else exc).__name__
            failures += 1
            print(f"GitHub APK {len(data)}/{size} ({reason})", flush=True)
            if failures >= 12:
                raise MirrorError("APK interruption budget exhausted") from None
            time.sleep(min(failures, 5))
    return bytes(data)


def api(url, **kwargs):
    return json.loads(read(url, **kwargs))


def tagged_commit(origin, tag):
    ref = f"refs/tags/{tag}"
    result = subprocess.run(
        ["git", "ls-remote", f"https://{origin}/{REPO}.git", ref, f"{ref}^{{}}"],
        text=True,
        capture_output=True,
        timeout=30,
        check=True,
    )
    refs = dict(
        line.split()[::-1]
        for line in result.stdout.splitlines()
        if len(line.split()) == 2
    )
    return refs.get(f"{ref}^{{}}", refs.get(ref))


def asset_index(release):
    assets = release.get("assets")
    if not isinstance(assets, list):
        raise MirrorError("Release asset list is missing")
    return {item["name"]: item for item in assets if item.get("name")}


def safe_asset(entry, host, expected_name):
    url = entry.get("browser_download_url", "")
    check_url(url)
    parsed = urlsplit(url)
    if (
        parsed.hostname != host
        or not parsed.path.startswith(f"/{REPO}/releases/download/")
        or not parsed.path.endswith(f"/{expected_name}")
    ):
        raise MirrorError(f"Invalid {host} link for {expected_name}")
    return url


def gitee_release(tag, token=None):
    try:
        result = api(f"{GE}/releases/tags/{tag}", token=token)
    except HTTPError as exc:
        if exc.code == 404:
            return None
        raise
    if result.get("tag_name") != tag or result.get("prerelease") is True:
        raise MirrorError("Unexpected Gitee release tag or release type")
    return result


def create_release(tag, commit, github, token):
    payload = urlencode(
        {
            "tag_name": tag,
            "target_commitish": commit,
            "name": github.get("name") or tag,
            "body": github.get("body") or "",
            "prerelease": "false",
        }
    ).encode()
    try:
        api(
            f"{GE}/releases",
            token=token,
            payload=payload,
            content_type="application/x-www-form-urlencoded",
            timeout=60,
        )
    except (TimeoutError, URLError, HTTPError):
        # An interrupted create may already be committed. Read before deciding.
        pass
    release = gitee_release(tag, token)
    if release is None:
        raise MirrorError("Gitee release was not created")
    return release


def upload(release_id, tag, name, data, token):
    boundary = secrets.token_hex(24)
    payload = (
        (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
            "Content-Type: application/octet-stream\r\n\r\n"
        ).encode()
        + data
        + f"\r\n--{boundary}--\r\n".encode()
    )
    for attempt, timeout in enumerate((90, 135, 180), 1):
        release = gitee_release(tag, token)
        if release is None or release.get("id") != release_id:
            raise MirrorError("Gitee release changed during upload")
        current = asset_index(release).get(name)
        if current:
            return current
        try:
            entry = api(
                f"{GE}/releases/{release_id}/attach_files",
                token=token,
                payload=payload,
                content_type=f"multipart/form-data; boundary={boundary}",
                timeout=timeout,
            )
            if entry.get("browser_download_url"):
                return entry
        except HTTPError as exc:
            if 400 <= exc.code < 500 and exc.code not in (408, 409, 429):
                raise MirrorError(f"Gitee rejected {name}: HTTP {exc.code}") from None
        except (TimeoutError, URLError):
            pass
        print(
            f"Upload attempt {attempt} for {name} did not return a confirmed attachment",
            flush=True,
        )
        time.sleep(10 * attempt)
    release = gitee_release(tag, token)
    if release and release.get("id") == release_id:
        current = asset_index(release).get(name)
        if current:
            return current
    raise MirrorError(f"Gitee upload did not complete: {name}")


def mirror(tag, audit):
    if tag and not TAG_RE.fullmatch(tag):
        raise MirrorError("Unexpected requested tag format")
    gh = api(f"{GH}/releases/tags/{tag}" if tag else f"{GH}/releases/latest")
    tag = gh.get("tag_name", "")
    if (
        not TAG_RE.fullmatch(tag)
        or gh.get("draft") is not False
        or gh.get("prerelease") is not False
    ):
        raise MirrorError("Source is not an official Look4Sat release")
    base = f"Look4Sat-{tag[1:]}.apk"
    names = (base + ".sha256", base + ".build-info.txt", base)
    source = asset_index(gh)
    for name in names:
        safe_asset(source[name], "github.com", name)
    sha_data = sidecar(source[names[0]])
    info_data = sidecar(source[names[1]])
    checksum = re.fullmatch(
        rf"([0-9a-fA-F]{{64}}) [ *]{re.escape(base)}\r?\n?", sha_data.decode()
    )
    commit = re.search(r"(?m)^commit=([0-9a-f]{40})\r?$", info_data.decode())
    if not checksum or not commit:
        raise MirrorError("GitHub release checksum or build metadata is invalid")
    expected = checksum[1].lower()
    commit = commit[1]
    if source[base].get("digest") not in (None, f"sha256:{expected}"):
        raise MirrorError("GitHub asset digest does not match the checksum")
    if any(tagged_commit(host, tag) != commit for host in ("github.com", "gitee.com")):
        raise MirrorError(
            "GitHub and Gitee tags must both match the signed build commit"
        )
    release = gitee_release(tag)
    existing = asset_index(release) if release else {}
    apk = github_apk(source[base]["id"], source[base].get("size"), expected)
    if hashlib.sha256(apk).hexdigest() != expected:
        raise MirrorError("GitHub APK failed its signed-release checksum")
    artifacts = dict(zip(names, (sha_data, info_data, apk)))
    missing = [name for name in names if name not in existing]
    for name in names:
        if name in existing:
            existing_url = safe_asset(existing[name], "gitee.com", name)
            existing_data = (
                download(existing_url) if name == base else read(existing_url, timeout=90)
            )
            if existing_data != artifacts[name]:
                raise MirrorError(
                    f"Existing Gitee attachment differs: {name}; refusing to overwrite"
                )
    if not audit and missing:
        token = os.environ.get("LOOK4SAT_MIRROR_TOKEN")
        if not token:
            raise MirrorError(
                "Set LOOK4SAT_MIRROR_TOKEN in the protected Gitee runner secret settings"
            )
        if release is None:
            release = create_release(tag, commit, gh, token)
        release_id = release.get("id")
        if not isinstance(release_id, int):
            raise MirrorError("Gitee release id is invalid")
        for name in missing:
            upload(release_id, tag, name, artifacts[name], token)
    if audit and missing:
        print(
            f"{tag}: official GitHub APK verified ({expected}); Gitee missing {', '.join(missing)}"
        )
        return 0
    if not audit and missing:
        # Resolve and verify the newly published files via anonymous metadata.
        public = gitee_release(tag)
        index = asset_index(public) if public else {}
        if not all(name in index for name in names):
            raise MirrorError("Gitee Release is not yet publicly complete")
        for name in missing:
            mirrored_url = safe_asset(index[name], "gitee.com", name)
            mirrored_data = (
                download(mirrored_url) if name == base else read(mirrored_url, timeout=90)
            )
            if mirrored_data != artifacts[name]:
                raise MirrorError(f"New Gitee attachment differs: {name}")
    print(f"{tag}: GitHub and Gitee anonymous downloads verified ({expected})")
    return 0


def reconcile():
    """Check recent releases so two publications between polls are not lost."""
    releases = api(f"{GH}/releases?per_page=20")
    if not isinstance(releases, list):
        raise MirrorError("GitHub releases list is missing")
    failed = False
    pending = []
    for release in releases:
        tag = release.get("tag_name", "")
        if (
            not TAG_RE.fullmatch(tag)
            or release.get("draft") is not False
            or release.get("prerelease") is not False
        ):
            continue
        core, extension = tag[1:].split("-ba7opf.")
        if tuple(map(int, core.split("."))) + tuple(map(int, extension.split("."))) < (
            4,
            4,
            8,
            23,
            10,
        ):
            continue
        apk = f"Look4Sat-{tag[1:]}.apk"
        try:
            destination = gitee_release(tag)
            index = asset_index(destination) if destination else {}
            if not all(
                name in index
                for name in (apk, apk + ".sha256", apk + ".build-info.txt")
            ):
                pending.append(tag)
        except (MirrorError, HTTPError, ValueError, URLError, TimeoutError) as exc:
            print(
                f"{tag}: cannot read mirror metadata ({type(exc).__name__})", flush=True
            )
            failed = True
    # Bound duration; the next schedule will pick up the rest.
    for tag in pending[:2]:
        try:
            mirror(tag, False)
        except (
            MirrorError,
            KeyError,
            ValueError,
            OSError,
            IncompleteRead,
            subprocess.SubprocessError,
        ) as exc:
            print(f"{tag}: {exc if isinstance(exc, MirrorError) else type(exc).__name__}", flush=True)
            failed = True
    if not pending and not failed:
        print("No missing assets in recent official releases")
    if len(pending) > 2:
        print(f"{len(pending) - 2} additional releases will be checked on the next run")
    return int(failed)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", default=os.environ.get("MIRROR_RELEASE_TAG", ""))
    parser.add_argument(
        "--reconcile",
        action="store_true",
        help="Fill gaps across recent stable releases",
    )
    parser.add_argument("--audit", action="store_true", help="Do not make any writes")
    args = parser.parse_args()
    try:
        if args.reconcile and not args.tag and not args.audit:
            return reconcile()
        return mirror(args.tag, args.audit)
    except HTTPError as exc:
        print(
            f"Mirror failed: {urlsplit(exc.url).hostname} returned HTTP {exc.code}",
            flush=True,
        )
        return 1
    except (
        MirrorError,
        KeyError,
        ValueError,
        OSError,
        IncompleteRead,
        subprocess.SubprocessError,
    ) as exc:
        print(f"Mirror failed: {exc if isinstance(exc, MirrorError) else type(exc).__name__}", flush=True)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
