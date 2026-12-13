"""Write release notes for one product from its Git history and GitHub pull requests."""

import argparse
import html
import json
import os
import re
import subprocess

from products import load_products
from release_tag import parse_tag


COMMIT_QUERY = """
query($owner: String!, $name: String!, $oid: GitObjectID!, $endCursor: String) {
  repository(owner: $owner, name: $name) {
    object(oid: $oid) {
      ... on Commit {
        author { name user { login } }
        associatedPullRequests(first: 100, after: $endCursor) {
          nodes { number title author { login } mergedAt mergeCommit { oid } baseRepository { nameWithOwner } }
          pageInfo { hasNextPage endCursor }
        }
      }
    }
  }
}
"""
SHARED_PATHS = ("LICENSE", ".mvn/", "mvnw", "mvnw.cmd")


def output(*args):
    return subprocess.check_output(args, text=True, encoding="utf-8", errors="replace")


def previous_tag(tag, published):
    product, version = parse_tag(tag)
    reachable = set(output("git", "tag", "--merged", "refs/tags/" + tag, "--list", product + "/v*").splitlines())
    current = tuple(map(int, version.split(".")))
    candidates = []
    for name in reachable.intersection(published):
        try:
            _, value = parse_tag(name)
        except ValueError:
            continue
        number = tuple(map(int, value.split(".")))
        if number < current:
            candidates.append((number, name))
    return max(candidates)[1] if candidates else None


def product_entry(commit, product):
    if not commit or not output("git", "ls-tree", "--name-only", commit, "--", "products.json"):
        return None
    return json.loads(output("git", "show", commit + ":products.json")).get(product)


def scoped_history(tag, previous, packages):
    product, _ = parse_tag(tag)
    revision = "refs/tags/" + tag
    if previous:
        revision = "refs/tags/" + previous + ".." + revision
    included = set(output("git", "rev-list", revision).splitlines())
    directories = ["modules/" + name for name in sorted(packages)]
    paths = [*directories, *SHARED_PATHS, "products.json"]
    fields = output("git", "log", "--reverse", "--topo-order", "--full-history", "-z",
                    "--format=%H%x00%P%x00%s", revision, "--", *paths).removesuffix("\0").split("\0")
    commits = []
    for oid, parents, subject in zip(fields[::3], fields[1::3], fields[2::3]):
        parent = oid + "^1" if parents else None
        # A merge may appear just because a path differs from its second parent.
        tree_args = [parent, oid] if parent else ["--root", oid]
        changed = set(output("git", "diff-tree", "-r", "--no-renames", "--no-commit-id", "--name-only",
                             "-z", *tree_args, "--", *paths).split("\0")) - {""}
        if "products.json" in changed and product_entry(oid, product) == product_entry(parent, product):
            changed.remove("products.json")
        if not changed:
            continue
        if not previous and "products.json" not in changed and not any(p.startswith("modules/") for p in changed):
            # On a first release, omit shared history from before this product's packages existed.
            if not output("git", "ls-tree", "--name-only", oid, "--", *directories):
                continue
        commits.append((oid, subject, len(parents.split()) > 1))
    return included, commits


def commit_details(repository, oid):
    owner, name = repository.split("/")
    pages = json.loads(output("gh", "api", "graphql", "--paginate", "--slurp",
                              "-f", "query=" + COMMIT_QUERY, "-f", "owner=" + owner,
                              "-f", "name=" + name, "-f", "oid=" + oid))
    commits = [page["data"]["repository"]["object"] for page in pages]
    if not commits or not all(commits):
        raise ValueError(f"GitHub could not resolve commit {oid}")
    author = commits[0]["author"] or {}
    login = (author.get("user") or {}).get("login")
    contributor = "@" + login if login else markdown(author.get("name") or "")
    pulls = [pr for commit in commits for pr in commit["associatedPullRequests"]["nodes"]]
    return contributor, pulls


def markdown(text):
    return re.sub(r"([\\`*_~\[\]])", r"\\\1", html.escape(" ".join(text.split()), quote=False)).replace("@", "&#64;")


def render_notes(repository, tag, previous, packages, details=commit_details):
    included, commits = scoped_history(tag, previous, packages)
    base = f"https://github.com/{repository}"
    pull_lines = {}
    commit_lines = []
    contributors = set()
    for oid, subject, is_merge in commits:
        author, pulls = details(repository, oid)
        merged = [pr for pr in pulls if pr["mergedAt"] and (pr["mergeCommit"] or {}).get("oid") in included
                  and (pr["baseRepository"] or {}).get("nameWithOwner", "").lower() == repository.lower()]
        if not is_merge or not merged:
            contributors.add(author)
        if not merged:
            commit_lines.append(f"- {markdown(subject)} ([{oid[:7]}]({base}/commit/{oid}))")
        for pr in merged:
            number = pr["number"]
            pull_lines[number] = f"- {markdown(pr['title'])} ([#{number}]({base}/pull/{number}))"
            if pr["author"]:
                contributors.add("@" + pr["author"]["login"])

    lines = [f"Changes since [{previous}]({base}/releases/tag/{previous})." if previous
             else f"First published release of {parse_tag(tag)[0]}."]
    if pull_lines:
        lines.extend(["", "## Pull requests", "", *(pull_lines[n] for n in sorted(pull_lines))])
    if commit_lines:
        lines.extend(["", "## Commits", "", *commit_lines])
    contributors.discard("")
    if contributors:
        lines.extend(["", "## Contributors", "", ", ".join(sorted(contributors, key=str.casefold))])
    if not commits:
        lines.extend(["", "No changes to this product's packages or shared build inputs."])
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("product")
    parser.add_argument("tag")
    args = parser.parse_args()
    product, _ = parse_tag(args.tag)
    if product != args.product:
        parser.error("The product must match the release tag")
    repository = os.environ["GITHUB_REPOSITORY"]
    released = output("gh", "api", "--paginate", f"repos/{repository}/releases?per_page=100",
                      "--jq", ".[] | select(.draft == false and .prerelease == false) | .tag_name").splitlines()
    previous = previous_tag(args.tag, released)
    packages = set(load_products("refs/tags/" + args.tag)[product]["packages"])
    if previous:
        packages.update(load_products("refs/tags/" + previous)[product]["packages"])
    print(render_notes(repository, args.tag, previous, packages))


if __name__ == "__main__":
    main()
