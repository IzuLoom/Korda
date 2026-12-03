"""Resolve a newly pushed release tag against the live Git remote."""

import argparse
import json
import os
import re
import subprocess
from pathlib import Path


def git(*args):
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8").strip()


def check(ref, sha, event, expected_tag_oid=None):
    numeric = r"(?:0|[1-9][0-9]*)"
    match = re.fullmatch(rf"refs/tags/v({numeric}\.{numeric}\.{numeric})", ref)
    if not match or event.get("ref") != ref:
        raise ValueError("Expected the pushed refs/tags/vMAJOR.MINOR.PATCH")
    if not (
        event.get("created") is True and event.get("deleted") is False and event.get("forced") is False
        and event.get("before") in ("0" * 40, "0" * 64)
    ):
        raise ValueError("Only the initial creation of a release tag is eligible")

    # Checkout fetches all tags. Compare the actual annotation object as well as
    # its peeled commit so an approval or rerun cannot silently adopt a moved tag.
    tag_oid = git("show-ref", "--hash", "--verify", ref)
    if expected_tag_oid is not None and tag_oid != expected_tag_oid:
        raise ValueError("The checked-out tag differs from the verified annotation")
    peeled = ref + "^{}"
    remote = {}
    for line in git("ls-remote", "--exit-code", "origin", ref, peeled).splitlines():
        oid, name = line.split("\t")
        remote[name] = oid
    commit = remote.get(peeled)
    if remote.get(ref) != tag_oid or not commit:
        raise ValueError("Expected an unchanged, annotated release tag on origin")
    annotation = subprocess.check_output(["git", "cat-file", "tag", tag_oid])
    tag = ref.removeprefix("refs/tags/")
    if not annotation.startswith(f"object {commit}\ntype commit\ntag {tag}\n".encode("ascii")):
        raise ValueError("The annotation must name this exact tag and point directly to a commit")
    if sha not in (tag_oid, commit) or event.get("after") not in (tag_oid, commit):
        raise ValueError("The release tag differs from the triggering push")
    if git("rev-parse", "HEAD") != commit:
        raise ValueError("Check out the exact tagged commit before validating the release")
    git("fetch", "--quiet", "--no-tags", "origin", "refs/heads/main")
    ancestor = subprocess.run(["git", "merge-base", "--is-ancestor", commit, "FETCH_HEAD"])
    if ancestor.returncode == 1:
        raise ValueError("The tagged commit must already belong to origin/main")
    ancestor.check_returncode()
    return {"version": match.group(1), "tag_oid": tag_oid, "commit": commit}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["check"])
    parser.parse_args()
    try:
        if os.environ.get("GITHUB_EVENT_NAME") != "push":
            raise ValueError("Expected a GitHub push event")
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        result = check(os.environ["GITHUB_REF"], os.environ["GITHUB_SHA"], event, os.environ.get("EXPECTED_TAG_OID"))
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Cannot authorize Maven Central release: {exc}\n")
    print(json.dumps(result))
    if "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            for key, value in result.items():
                print(f"{key}={value}", file=output)


if __name__ == "__main__":
    main()
