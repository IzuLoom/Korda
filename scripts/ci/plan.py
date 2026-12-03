"""Select Maven product checks between two committed Git trees."""

import argparse
import json
import os
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

from products import GROUP, documentation, git, maven_modules, paths, reactor_settings, registry, tree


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


def affected_modules(base, head, modules, settings, products):
    previous = maven_modules(base)
    known = modules.keys() | previous.keys()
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
            shipped.update(modules)
        elif path == "products.json":
            old = registry(base, previous) if git("ls-tree", base, "--", "products.json") else {}
            for product, spec in products.items():
                if spec != old.get(product):
                    selected.update(spec["packages"])
        elif path == "pom.xml" and settings == reactor_settings(base, previous):
            continue  # Product additions and removals are already routed through their own POMs.
        elif not documentation(path):
            selected.update(modules)

    selected.update(dependents(shipped, previous))
    selected.update(dependents(shipped, modules))
    return selected & modules.keys()


def plan(base, head, *, full=False):
    head = tree(head)
    modules = maven_modules(head)
    settings = reactor_settings(head, modules)
    products = registry(head, modules)
    selected = set(modules) if full else affected_modules(tree(base), head, modules, settings, products)
    return {
        "modules": sorted(selected),
        "versions": {name: modules[name].version for name in sorted(selected)},
        "products": sorted(product for product, spec in products.items() if selected.intersection(spec["packages"])),
        "smoke": {name: output for spec in products.values() for name, output in spec["smoke"].items() if name in selected},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", nargs="?", help="base commit of the change")
    parser.add_argument("head", nargs="?", default="HEAD", help="commit that CI builds")
    parser.add_argument("--full", action="store_true", help="verify all products")
    args = parser.parse_args()
    if not args.full and not args.base:
        parser.error("provide a base commit or use --full")
    try:
        result = plan(args.base, args.head, full=args.full)
    except (ValueError, ET.ParseError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Cannot plan module CI: {exc}\n")
    data = json.dumps(result, separators=(",", ":"))
    print(data)
    if "GITHUB_OUTPUT" in os.environ:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            print("plan=" + data, file=output)


if __name__ == "__main__":
    main()
