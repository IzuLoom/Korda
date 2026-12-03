"""Read the product registry and its Maven packages from a committed Git tree."""

import argparse
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from dataclasses import dataclass

PRODUCT_ID = r"[a-z][a-z0-9-]*"
_NUMBER = r"(?:0|[1-9][0-9]*)"
STABLE_VERSION = rf"{_NUMBER}\.{_NUMBER}\.{_NUMBER}"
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
class MavenModule:
    version: str
    dependencies: set


def maven_modules(revision):
    modules = {}
    module_paths = paths("ls-tree", "-rz", "--name-only", revision, "--", "modules/")
    for path in module_paths:
        parts = path.split("/")
        if len(parts) != 3 or parts[-1] != "pom.xml":
            continue
        name = parts[1]
        pom = ET.fromstring(git("cat-file", "blob", revision + ":" + path))
        if not re.fullmatch(PRODUCT_ID, name) or (
            pom.findtext(MAVEN + "groupId") != GROUP or pom.findtext(MAVEN + "artifactId") != name
        ):
            raise ValueError(f"{path} must declare standalone module {GROUP}:{name}")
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
        modules[name] = MavenModule(version, dependencies)

    for path in module_paths:
        parts = path.split("/", 2)
        if len(parts) == 3 and parts[1] not in modules and not documentation(path.removeprefix("modules/")):
            raise ValueError(f"{path} has no owning product at modules/{parts[1]}/pom.xml")
    return modules


def reactor_settings(revision, modules):
    """Check module membership and return the remaining reactor-wide settings."""
    if not git("ls-tree", revision, "--", "pom.xml"):
        if modules:
            raise ValueError("Register the Maven products in the root reactor pom.xml")
        return None
    root = ET.fromstring(git("cat-file", "blob", revision + ":pom.xml"))
    members = root.find(MAVEN + "modules")
    expected = {f"modules/{name}" for name in modules}
    registered = set()
    if members is not None:
        for entry in members.findall(MAVEN + "module"):
            path = (entry.text or "").strip()
            if path not in expected:
                raise ValueError(f"Unknown reactor module {path}")
            if path in registered:
                raise ValueError(f"Duplicate reactor registration for {path}")
            registered.add(path)
            members.remove(entry)
    if expected - registered:
        raise ValueError(f"Register these modules in pom.xml: {', '.join(sorted(expected - registered))}")
    return ET.canonicalize(ET.tostring(root, encoding="unicode"), strip_text=True)


def unique_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate key in products.json: {key}")
        result[key] = value
    return result


def registry(revision, modules):
    if not git("ls-tree", revision, "--", "products.json"):
        if modules:
            raise ValueError("Register every Maven package in products.json")
        return {}
    products = json.loads(git("cat-file", "blob", revision + ":products.json"), object_pairs_hook=unique_keys)
    if not isinstance(products, dict):
        raise ValueError("products.json must map product IDs to package registrations")
    owned = set()
    for product, spec in products.items():
        if not re.fullmatch(PRODUCT_ID, product) or not isinstance(spec, dict) or set(spec) - {"packages", "smoke"}:
            raise ValueError(f"Invalid product registration: {product}")
        packages = spec.get("packages")
        if not isinstance(packages, list) or not packages:
            raise ValueError(f"{product} must register a non-empty packages list")
        for package in packages:
            if not isinstance(package, str) or package not in modules:
                raise ValueError(f"{product} contains an unknown package: {package}")
            if package in owned:
                raise ValueError(f"Duplicate package ownership: {package}")
            owned.add(package)
        smoke = spec.setdefault("smoke", {})
        if not isinstance(smoke, dict) or set(smoke) - set(packages):
            raise ValueError(f"{product} smoke keys must name its own packages")
        if any(not isinstance(value, str) or value.splitlines() != [value] or "\0" in value for value in smoke.values()):
            raise ValueError(f"{product} smoke outputs must be nonempty single-line strings")
    missing = modules.keys() - owned
    if missing:
        raise ValueError(f"Register these packages in products.json: {', '.join(sorted(missing))}")
    return products


def load_products(ref="HEAD"):
    revision = tree(ref)
    modules = maven_modules(revision)
    reactor_settings(revision, modules)
    return registry(revision, modules)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("product", help="registered product ID")
    parser.add_argument("--tree", default="HEAD", help="Git revision containing products.json")
    args = parser.parse_args()
    try:
        products = load_products(args.tree)
        if args.product not in products:
            raise ValueError(f"Unknown product: {args.product}")
        print(json.dumps(products[args.product], separators=(",", ":")))
    except (ValueError, ET.ParseError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Invalid product registry: {exc}\n")


if __name__ == "__main__":
    main()
