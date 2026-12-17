#!/usr/bin/env python3
"""Prepare verified GitHub assets for Gitee Go's native Release step."""

import hashlib
import re
import sys
from pathlib import Path

from gitee_release_mirror import (
    GH,
    TAG_RE,
    MirrorError,
    api,
    asset_index,
    gitee_release,
    read,
    safe_asset,
    tagged_commit,
)


def prepare(out):
    release = api(f"{GH}/releases/latest")
    tag = release.get("tag_name", "")
    if (
        not TAG_RE.fullmatch(tag)
        or release.get("draft") is not False
        or release.get("prerelease") is not False
    ):
        raise MirrorError("Latest GitHub release is not an official Look4Sat build")
    if gitee_release(tag) is not None:
        raise MirrorError(f"{tag} already has a Gitee release; native publisher refuses to overwrite")

    base = f"Look4Sat-{tag[1:]}.apk"
    names = (base + ".sha256", base + ".build-info.txt", base)
    assets = asset_index(release)
    urls = [safe_asset(assets[name], "github.com", name) for name in names]
    sha_data, info_data = [read(url) for url in urls[:2]]
    checksum = re.fullmatch(rf"([0-9a-fA-F]{{64}}) [ *]{re.escape(base)}\r?\n?", sha_data.decode())
    commit = re.search(r"(?m)^commit=([0-9a-f]{40})\r?$", info_data.decode())
    if not checksum or not commit:
        raise MirrorError("Invalid GitHub checksum or build metadata")
    expected = checksum[1].lower()
    if assets[base].get("digest") not in (None, f"sha256:{expected}"):
        raise MirrorError("GitHub asset digest disagrees with the checksum")
    if any(tagged_commit(host, tag) != commit[1] for host in ("github.com", "gitee.com")):
        raise MirrorError("Both existing tags must match the signed build commit")
    apk = read(urls[2], timeout=90)
    if hashlib.sha256(apk).hexdigest() != expected:
        raise MirrorError("GitHub APK failed checksum verification")
    if gitee_release(tag) is not None:
        raise MirrorError(f"{tag} acquired a Gitee release during staging; refusing to overwrite")

    out.mkdir(exist_ok=False)
    for name, data in zip(names, (sha_data, info_data, apk)):
        (out / name).write_bytes(data)
    (out / "release-notes.md").write_text(
        release.get("body") or f"Official Look4Sat APK: {tag}\n",
        encoding="utf-8",
    )
    print(f"Staged verified {tag} ({expected})")
    return tag, base


def main():
    try:
        tag, base = prepare(Path("native-release"))
        with Path("GITEE_PARAMS").open("a", encoding="utf-8") as params:
            params.write(f"NATIVE_MIRROR_TAG={tag}\nNATIVE_MIRROR_APK={base}\n")
    except (RuntimeError, OSError, ValueError, KeyError) as exc:
        print(f"Native release blocked: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
