"""Create exactly one missing public CNB tag from verified GitHub release bytes."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from tempfile import TemporaryDirectory

from cnb_release import Blocked, SOURCE, TAG, require, source

GITHUB_GIT = f"https://github.com/{SOURCE}.git"
CNB_GIT = f"https://cnb.cool/{SOURCE}.git"


def git(cwd, *args, auth=None):
    env = {k: v for k, v in os.environ.items() if k.lower() in
           ("path", "https_proxy", "no_proxy", "ssl_cert_file")}
    env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, LC_ALL="C",
               GIT_TERMINAL_PROMPT="0")
    if auth:
        env.update(GIT_ASKPASS=str(auth), CNB_GIT_WRITE_TOKEN=os.environ["CNB_GIT_WRITE_TOKEN"])
    return subprocess.run(["git", "-c", "http.followRedirects=false", "-c", "credential.helper=",
                           "-c", "push.followTags=false", *args], cwd=cwd, env=env,
                          capture_output=True, text=True, timeout=240)


def target(cwd, ref):
    result = git(cwd, "ls-remote", "--exit-code", "--tags", CNB_GIT, ref, ref + "^{}")
    if result.returncode == 2 and not result.stdout:
        return None
    require(result.returncode == 0, "cannot read public CNB refs; not treating this as a missing tag")
    refs = {}
    for line in result.stdout.splitlines():
        oid, name = line.split("\t")
        require(name in (ref, ref + "^{}") and name not in refs and
                re.fullmatch("[0-9a-f]{40}", oid), "invalid public CNB ref")
        refs[name] = oid
    require(ref in refs, "missing direct CNB ref in successful response")
    return refs.get(ref + "^{}", refs[ref])


def sync(tag, commit):
    require(TAG.fullmatch(tag) and re.fullmatch("[0-9a-f]{40}", commit), "invalid source tag or commit")
    ref = "refs/tags/" + tag
    with TemporaryDirectory() as tmp:
        require(git(tmp, "init", "--bare", ".").returncode == 0, "cannot initialize temporary repo")
        current = target(tmp, ref)
        if current is not None:
            require(current == commit, "CNB tag conflicts; refusing to update it")
            print(f"CNB tag already matches {tag} {commit}")
            return
        require(os.environ.get("CNB_GIT_WRITE_TOKEN"), "missing CNB_GIT_WRITE_TOKEN (repo-code:rw for the mirror only)")
        require(git(tmp, "fetch", "--no-tags", GITHUB_GIT, f"{ref}:{ref}").returncode == 0,
                "could not fetch the exact GitHub release tag")
        peeled = git(tmp, "rev-parse", "--verify", ref + "^{commit}")
        require(peeled.returncode == 0 and peeled.stdout.strip() == commit, "GitHub tag changed after verification")
        helper = Path(tmp) / "askpass"
        helper.write_text("#!/bin/sh\ncase \"$1\" in\n"
                          "  \"Password for 'https://cnb@cnb.cool': \"*) printf '%s\\n' \"$CNB_GIT_WRITE_TOKEN\" ;;\n"
                          "  *) exit 1 ;;\nesac\n")
        helper.chmod(0o700)
        # No credential in URL/config/arguments; no branch, no --tags, no force.
        pushed = git(tmp, "-c", "credential.username=cnb", "push",
                     CNB_GIT, f"{ref}:{ref}", auth=helper)
        observed = target(tmp, ref)
        # After a successfully acknowledged push, allow a short public-read lag.
        # Never retry a write. A different commit or read error stops immediately.
        if pushed.returncode == 0:
            for delay in (1, 3, 6):
                if observed is not None:
                    break
                time.sleep(delay)
                observed = target(tmp, ref)
        require(observed == commit,
                "CNB did not expose the verified tag; check repo-code:rw and tag protection before retrying")
        if pushed.returncode:
            print("Push was not acknowledged; anonymous verification confirms the requested commit.")
        print(f"Verified CNB tag {tag} {commit}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True)
    args = parser.parse_args()
    try:
        commit, _, _ = source(args.tag)
        sync(args.tag, commit)
    except Blocked as exc:
        print(f"Stopped: {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(type(exc).__name__, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
