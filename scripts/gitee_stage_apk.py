"""Prepare an immutable handoff from a published release, without any uploads."""
import argparse
import hashlib
import os
import re
import tempfile
from pathlib import Path

from gitee_release_mirror import GH, MAX_BYTES, TAG_RE, api, asset_index, download, safe_asset


def stage(tag, directory):
    if not TAG_RE.fullmatch(tag):
        raise ValueError()
    release = api(f"{GH}/releases/tags/{tag}")
    if (release["tag_name"] != tag or release["prerelease"] is not False
            or release["draft"] is not False):
        raise ValueError()
    name = f"Look4Sat-{tag[1:]}.apk"
    asset = asset_index(release)[name]
    digest = re.fullmatch(r"sha256:([0-9a-f]{64})", asset["digest"])
    if not digest or not 0 < asset["size"] <= MAX_BYTES:
        raise ValueError()
    data = download(safe_asset(asset, "github.com", name))
    if len(data) != asset["size"] or hashlib.sha256(data).hexdigest() != digest[1]:
        raise ValueError()
    directory.mkdir(parents=True, exist_ok=True)
    target = directory / (digest[1] + ".apk")
    with tempfile.NamedTemporaryFile(dir=directory) as tmp:
        tmp.write(data)
        tmp.flush()
        try:
            os.link(tmp.name, target)
        except FileExistsError:
            with target.open("rb") as existing:
                if existing.read(len(data) + 1) != data:
                    raise ValueError()
    print(target.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("tag")
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    try:
        stage(args.tag, args.directory)
    except Exception as exc:
        raise SystemExit(type(exc).__name__) from None
