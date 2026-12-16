"""Anonymous, download-only acceptance of the pinned official 23.10 APK."""
import hashlib

from gitee_release_mirror import MirrorError, ranged_apk

ASSET_ID = 864118771
SIZE = 10940223
SHA256 = "1728e3e678cf64c9e3b97e148e068e6b5cddcbc481c4afe30ee9c40b6aac1a01"


def main():
    # Always exercise the network, even if staging or mirror secrets exist.
    print(f"23.10 api.github.com asset={ASSET_ID} read-only", flush=True)
    try:
        data = ranged_apk(ASSET_ID, SIZE)
        digest = hashlib.sha256(data).hexdigest()
        if len(data) != SIZE or digest != SHA256:
            raise MirrorError("APK size or SHA-256 mismatch")
    except Exception as exc:
        print(exc if isinstance(exc, MirrorError) else type(exc).__name__, flush=True)
        return 1
    print(f"VERIFIED 23.10 bytes={len(data)} sha256={digest}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
