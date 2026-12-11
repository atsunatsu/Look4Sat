# Gitee-side mirror for signed Look4Sat releases

GitHub remains the only builder and signer. Gitee Go runs the copy in Gitee's
CI environment and accepts only published, non-prerelease Look4Sat assets.
It verifies both tags against GitHub's signed-release build metadata, hashes
the original APK, and verifies the public Gitee downloads. It never moves
tags or deletes/replaces an existing attachment. A hash mismatch fails closed.

## One-time setup on the Gitee mirror

1. Enable Gitee Go for `atsunatsu/Look4Sat` without generating unrelated template
   commits. Load the workflow definition on the mirrored `main` branch:
   `.workflow/Look4SatReleaseMirror.yml`.
2. Provide `LOOK4SAT_MIRROR_TOKEN` as a protected runner secret visible only to
   this release job on trusted `main`. Use Gitee repository release-write
   permission; do not place the value in the YAML, PR, logs, or chat. The
   GitHub-side Actions secret is not an interchangeable runner secret. If the
   Gitee plan cannot securely inject a secret into this job, do not activate it.
3. Run once from `main` with optional non-secret `MIRROR_RELEASE_TAG` set to
   `v4.4.8-ba7opf.23.10`. The job must report verified anonymous downloads;
   independently download the Gitee APK and compare its SHA-256 with GitHub.
4. Once the Gitee job is proven and the schedule works, retire the automatic
   GitHub-side attachment upload. Keep its manual repair path if desired.
   Until cutover, don't run both upload paths for the same tag simultaneously.

Without an override, the scheduled job checks up to 20 recent official
releases from 23.10 onward every six hours and repairs up to two incomplete
versions per pass. It skips complete versions; deliberately use the audit
command below for an independent check of any specific tag. Monitor Gitee Go
minutes and failed runs. Do not enable paid capacity for this mirror.

Read-only local verification (no token needed):

```sh
python3 scripts/gitee_release_mirror.py --audit --tag v4.4.8-ba7opf.23.10
```

A successful audit can explicitly report missing mirror files; only the
“GitHub and Gitee anonymous downloads verified” line means the mirror is ready.
