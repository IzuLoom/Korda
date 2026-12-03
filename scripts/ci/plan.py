"""Select Maven product checks and release candidates between committed Git trees."""

import argparse
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path

GROUP = "io.github.izuloom.korda"
MAVEN = "{http://maven.apache.org/POM/4.0.0}"


def git(*args):
    return subprocess.check_output(["git", *args])


def paths(*args):
    return [os.fsdecode(path) for path in git(*args).split(b"\0") if path]


def tree(ref):
    return git("rev-parse", "--verify", "--end-of-options", ref + "^{tree}").decode().strip()


def documentation(path):
    return (
        path.startswith(("docs/", ".github/ISSUE_TEMPLATE/"))
        or ("/" not in path and path.lower().endswith(".md"))
        or (path.startswith(".github/") and path.count("/") == 1 and path.lower().endswith(".md"))
    )


@dataclass
class Product:
    version: str
    dependencies: set


def catalog(revision):
    products = {}
    module_paths = paths("ls-tree", "-rz", "--name-only", revision, "--", "modules/")
    for path in module_paths:
        parts = path.split("/")
        if len(parts) != 3 or parts[-1] != "pom.xml":
            continue
        name = parts[1]
        pom = ET.fromstring(git("cat-file", "blob", revision + ":" + path))
        if not re.fullmatch(r"[a-z][a-z0-9-]*", name) or (
            pom.findtext(MAVEN + "groupId") != GROUP or pom.findtext(MAVEN + "artifactId") != name
        ):
            raise ValueError(f"{path} must declare standalone product {GROUP}:{name}")
        version = pom.findtext(MAVEN + "version", "")
        if not re.fullmatch(r"[0-9][A-Za-z0-9_.-]*", version):
            raise ValueError(f"{path} must declare a literal product version")

        # Include profile and managed dependencies conservatively. An unresolved
        # coordinate can match a sibling, so it must not prune that sibling's checks.
        properties = {node.tag.removeprefix(MAVEN): node.text for node in pom.findall(f"{MAVEN}properties/*")}
        properties.update({"project.groupId": GROUP, "project.artifactId": name})

        def resolve(node, field):
            value = node.findtext(MAVEN + field, "")
            if value.startswith("${") and value.endswith("}"):
                return properties.get(value[2:-1]) or value
            return value

        dependencies = set()
        for dep in pom.iter(MAVEN + "dependency"):
            group = resolve(dep, "groupId")
            if group == GROUP or "${" in group:
                artifact = resolve(dep, "artifactId")
                dependencies.add("*" if "${" in artifact else artifact)
        products[name] = Product(version, dependencies)

    for path in module_paths:
        parts = path.split("/", 2)
        if len(parts) == 3 and parts[1] not in products and not documentation(path.removeprefix("modules/")):
            raise ValueError(f"{path} has no owning product at modules/{parts[1]}/pom.xml")
    return products


def dependents(roots, products):
    affected = set(roots)
    while affected:
        additions = {
            name for name, product in products.items()
            if product.dependencies & affected or "*" in product.dependencies
        } - affected
        if not additions:
            break
        affected.update(additions)
    return affected


def reactor_settings(revision, products):
    """Check product membership and return the remaining reactor-wide settings."""
    if not git("ls-tree", revision, "--", "pom.xml"):
        if products:
            raise ValueError("Register the Maven products in the root reactor pom.xml")
        return None
    root = ET.fromstring(git("cat-file", "blob", revision + ":pom.xml"))
    members = root.find(MAVEN + "modules")
    expected = {f"modules/{name}" for name in products}
    registered = set()
    if members is not None:
        for entry in members.findall(MAVEN + "module"):
            path = (entry.text or "").strip()
            if path in expected:
                if path in registered:
                    raise ValueError(f"Duplicate reactor registration for {path}")
                registered.add(path)
                members.remove(entry)
    if expected - registered:
        raise ValueError(f"Register these modules in pom.xml: {', '.join(sorted(expected - registered))}")
    return ET.canonicalize(ET.tostring(root, encoding="unicode"), strip_text=True)


def plan(base, head, *, full=False, check_versions=False):
    head = tree(head)
    products = catalog(head)
    settings = reactor_settings(head, products)
    if full:
        return {"modules": sorted(products), "releases": [], "versions": {n: p.version for n, p in products.items()}}

    base = tree(base)
    previous = catalog(base)
    known = products.keys() | previous.keys()
    selected = set()
    shipped = set()
    for path in paths("diff", "--no-ext-diff", "--no-renames", "--name-only", "-z", base, head):
        parts = path.split("/", 2)
        if len(parts) == 3 and parts[0] == "modules" and parts[1] in known:
            name, relative = parts[1:]
            if documentation(relative):
                continue
            selected.add(name)
            if not relative.startswith("src/test/"):
                shipped.add(name)
        elif path == "LICENSE":  # Every product includes the repository license in its JAR.
            shipped.update(products)
        elif path == "pom.xml" and settings == reactor_settings(base, previous):
            continue  # Product additions and removals are already routed through their own POMs.
        elif not documentation(path):
            selected.update(products)

    selected.update(dependents(shipped, previous))
    selected.update(dependents(shipped, products))
    selected.intersection_update(products)
    releases = []
    for name in sorted(shipped & products.keys()):
        version = products[name].version
        if name in previous and previous[name].version == version:
            if check_versions:
                raise ValueError(f"Bump modules/{name}/pom.xml from {version} for its changed release contents")
        elif version.upper().endswith("-SNAPSHOT"):
            if check_versions:
                raise ValueError(f"Use a release version in modules/{name}/pom.xml before merging to main")
        else:
            releases.append(name)

    modules = sorted(selected)
    return {"modules": modules, "releases": releases, "versions": {n: products[n].version for n in modules}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", nargs="?", help="base commit of the change")
    parser.add_argument("head", nargs="?", default="HEAD", help="commit that CI builds")
    parser.add_argument("--full", action="store_true", help="verify all products without publishing")
    parser.add_argument("--check-versions", action="store_true", help="require release versions for changed products")
    args = parser.parse_args()
    if not args.full and not args.base:
        parser.error("provide a base commit or use --full")
    try:
        result = plan(args.base, args.head, full=args.full, check_versions=args.check_versions)
    except (ValueError, ET.ParseError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Cannot plan module CI: {exc}\n")
    data = json.dumps(result, separators=(",", ":"))
    print(data)
    if "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            print("plan=" + data, file=output)


if __name__ == "__main__":
    main()
