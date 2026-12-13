"""Resolve product releases from new tags or an explicit main-branch dispatch."""

import argparse
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

from products import PRODUCT_ID, STABLE_VERSION, load_products


def git(*args):
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8").strip()


def parse_tag(tag):
    match = re.fullmatch(rf"({PRODUCT_ID})/v({STABLE_VERSION})", tag)
    if not match:
        raise ValueError("Expected a release tag named PRODUCT/vMAJOR.MINOR.PATCH")
    return match.groups()


def event_tag(kind, ref, event):
    if ref != "refs/heads/main":
        raise ValueError("Release Product must run on main")
    if kind == "workflow_dispatch":
        if event.get("ref") not in ("main", ref):
            raise ValueError("Dispatch a product release from main")
        inputs = event.get("inputs", {})
        product, version = inputs.get("product"), inputs.get("version")
        if not isinstance(product, str) or not re.fullmatch(PRODUCT_ID, product):
            raise ValueError("Select a registered product")
        if not isinstance(version, str) or not re.fullmatch(STABLE_VERSION, version):
            raise ValueError("Enter a stable MAJOR.MINOR.PATCH version")
        return f"{product}/v{version}", None
    if kind != "repository_dispatch" or event.get("action") != "product-tag-pushed":
        raise ValueError("Expected an explicit main dispatch or a forwarded product tag push")
    push = event.get("client_payload", {}).get("push", {})
    source_ref = push.get("ref", "")
    if not isinstance(source_ref, str) or not source_ref.startswith("refs/tags/"):
        raise ValueError("Expected the original product tag ref")
    if not (
        push.get("created") is True and push.get("deleted") is False and push.get("forced") is False
        and push.get("before") in ("0" * 40, "0" * 64)
    ):
        raise ValueError("Only the initial creation of a product tag is eligible")
    return source_ref.removeprefix("refs/tags/"), push


def remote_tag(ref):
    rows = git("ls-remote", "origin", ref, ref + "^{}").splitlines()
    return {name: oid for oid, name in (line.split("\t") for line in rows)}


def create_tag(tag, commit):
    # GitHub's authenticated checkout supplies the token for this push. No force
    # is allowed. If a concurrent dispatch wins, verify its live object below.
    ref = "refs/tags/" + tag
    git("-c", "user.name=github-actions[bot]", "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com",
        "tag", "--no-sign", "-a", "-m", f"Release {tag}", tag, commit)
    pushed = subprocess.run(["git", "push", "origin", f"{ref}:{ref}"])
    remote = remote_tag(ref)
    if not remote:
        pushed.check_returncode()
        raise ValueError("The new product tag is missing on origin")
    return remote


def check(ref, sha, event, expected_tag_oid=None, *, kind, prepare=False):
    tag, push = event_tag(kind, ref, event)
    product, version = parse_tag(tag)
    ref = "refs/tags/" + tag
    remote = remote_tag(ref)
    tag_oid, tagged_commit = remote.get(ref), remote.get(ref + "^{}")
    if push is not None:
        # repository_dispatch runs at the default branch tip. Authorize the
        # original push against the live ref, never substitute the workflow SHA.
        if not tag_oid or not tagged_commit:
            raise ValueError("Expected an annotated product release tag on origin")
        if push.get("tag_oid") != tag_oid or any(push.get(key) not in (tag_oid, tagged_commit) for key in ("sha", "after")):
            raise ValueError("The live release tag differs from the triggering push")
        commit = tagged_commit
    else:
        commit = sha
        if not re.fullmatch(r"(?:[0-9a-f]{40}|[0-9a-f]{64})", commit):
            raise ValueError("Expected the selected main commit SHA")
        if remote and tagged_commit != commit:
            raise ValueError("The existing annotated tag must point at the exact selected commit")

    git("fetch", "--quiet", "--no-tags", "origin", "refs/heads/main")
    ancestor = subprocess.run(["git", "merge-base", "--is-ancestor", commit, "FETCH_HEAD"])
    if ancestor.returncode == 1:
        raise ValueError("The release commit must already belong to origin/main")
    ancestor.check_returncode()
    products = load_products(commit)
    if product not in products:
        raise ValueError(f"Unknown release product: {product}")

    if not remote and kind == "workflow_dispatch" and prepare and not expected_tag_oid:
        remote = create_tag(tag, commit)
        tag_oid, tagged_commit = remote.get(ref), remote.get(ref + "^{}")
    if not tag_oid or tagged_commit != commit:
        raise ValueError("Expected an annotated product release tag at the selected commit on origin")
    if expected_tag_oid and expected_tag_oid != tag_oid:
        raise ValueError("The live tag differs from the verified annotation")
    # An existing annotation may be absent from a checkout of the main branch.
    # Retrieve the object without replacing any local tag.
    if subprocess.run(["git", "cat-file", "-e", tag_oid], stderr=subprocess.DEVNULL).returncode:
        git("fetch", "--quiet", "--no-tags", "origin", ref)
    annotation = subprocess.check_output(["git", "cat-file", "tag", tag_oid])
    if not annotation.startswith(f"object {commit}\ntype commit\ntag {tag}\n".encode("ascii")):
        raise ValueError("The annotation must name this exact tag and point directly to a commit")
    return {"product": product, "version": version, "tag": tag, "tag_oid": tag_oid, "commit": commit,
            **products[product]}


def check_source(result, *, product, version, commit, tag_oid, trigger):
    """Bind the live annotation to the stamp before running any tagged code."""
    expected = {"product": product, "version": version, "commit": commit, "tag_oid": tag_oid}
    if not tag_oid or any(result[key] != value for key, value in expected.items()):
        raise ValueError("Release source differs from the approved tag, commit, product or version")
    if git("rev-parse", "HEAD") != trigger:
        raise ValueError("Release controls must be loaded from the triggering main revision")
    git("merge-base", "--is-ancestor", commit, "HEAD")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["prepare", "check", "check-source"], help="prepare may create a tag during dispatch")
    args = parser.parse_args()
    try:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        result = check(os.environ["GITHUB_REF"], os.environ["GITHUB_SHA"], event, os.environ.get("EXPECTED_TAG_OID"),
                       kind=os.environ["GITHUB_EVENT_NAME"], prepare=args.command == "prepare")
        if args.command == "check-source":
            check_source(result, product=os.environ["PRODUCT"], version=os.environ["VERSION"],
                         commit=os.environ["SOURCE_COMMIT"], tag_oid=os.environ["EXPECTED_TAG_OID"],
                         trigger=os.environ["GITHUB_SHA"])
    except (ValueError, KeyError, OSError, ET.ParseError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Cannot prepare product release: {exc}\n")
    print(json.dumps(result))
    if "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            for key, value in result.items():
                if isinstance(value, (list, dict)):
                    value = json.dumps(value, separators=(",", ":"))
                print(f"{key}={value}", file=output)


if __name__ == "__main__":
    main()
