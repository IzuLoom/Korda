"""Materialize one product version in its standalone consumer POMs."""

import argparse
import re
import xml.etree.ElementTree as ET
from pathlib import Path
from xml.dom import Node, minidom

from products import GROUP, MAVEN, STABLE_VERSION, load_products


def check(pom, module, version):
    expected = {"groupId": GROUP, "artifactId": module, "version": version, "packaging": "jar"}
    for field, required in expected.items():
        actual = pom.findtext(MAVEN + field, "jar" if field == "packaging" else None)
        if actual != required:
            raise ValueError(f"{module} declares {field}={actual!r}, expected {required!r}")


def children(element):
    return {node.localName: node for node in element.childNodes
            if node.nodeType == Node.ELEMENT_NODE and node.namespaceURI == element.namespaceURI}


def contents(element):
    return "".join(node.data for node in element.childNodes if node.nodeType == Node.TEXT_NODE).strip()


def write_version(element, version):
    fields = children(element)
    field = fields.get("version")
    if field is None:
        prefix = element.prefix + ":" if element.prefix else ""
        field = element.ownerDocument.createElementNS(element.namespaceURI, prefix + "version")
        element.appendChild(field)
    for node in list(field.childNodes):
        field.removeChild(node)
    field.appendChild(element.ownerDocument.createTextNode(version))


def materialize(data, module, packages, version):
    doc = minidom.parseString(data)
    project = doc.documentElement
    fields = children(project)
    if "version" not in fields:
        raise ValueError(f"{module} must declare its own version")
    write_version(project, version)

    properties = {}
    if "properties" in fields:
        properties = {key: contents(node) for key, node in children(fields["properties"]).items()}
    properties.update({"project.groupId": GROUP, "project.artifactId": module, "project.version": version})

    def resolve(node):
        value = contents(node)
        return re.sub(r"\$\{([^}]+)\}", lambda match: properties.get(match[1], match[0]), value)

    for dependency in project.getElementsByTagNameNS(project.namespaceURI, "dependency"):
        if dependency.parentNode.localName != "dependencies":
            continue
        dep = children(dependency)
        if "groupId" not in dep or "artifactId" not in dep:
            raise ValueError(f"{module} dependency must declare groupId and artifactId")
        group, artifact = resolve(dep["groupId"]), resolve(dep["artifactId"])
        if "${" in group or (group == GROUP and "${" in artifact):
            raise ValueError(f"{module} cannot resolve dependency coordinates {group}:{artifact}")
        if group == GROUP and artifact in packages:
            # Explicit in the consumer POM, including managed, property-based and profile dependencies.
            write_version(dependency, version)
        elif group == GROUP and "version" in dep and resolve(dep["version"]).endswith("-SNAPSHOT"):
            raise ValueError(f"{module} depends on an unreleased package outside this product: {artifact}")

    body = "".join(node.toxml() for node in doc.childNodes)
    result = ('<?xml version="1.0" encoding="UTF-8"?>\n' + body + "\n").encode()
    check(ET.fromstring(result), module, version)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("product")
    parser.add_argument("version")
    args = parser.parse_args()
    if not re.fullmatch(STABLE_VERSION, args.version):
        parser.error("Expected a stable MAJOR.MINOR.PATCH version")
    try:
        packages = load_products()[args.product]["packages"]
        updated = {}
        for package in packages:
            path = Path("modules") / package / "pom.xml"
            updated[path] = materialize(path.read_bytes(), package, packages, args.version)
        for path, data in updated.items():
            path.write_bytes(data)
    except (ValueError, KeyError, OSError) as exc:
        parser.exit(1, f"Cannot materialize release version: {exc}\n")


if __name__ == "__main__":
    main()
