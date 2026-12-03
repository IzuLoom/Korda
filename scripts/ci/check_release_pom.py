"""Validate the POM that Maven will sign and upload for a tag."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from plan import GROUP, MAVEN


def check(pom, module, version):
    expected = {"groupId": GROUP, "artifactId": module, "version": version, "packaging": "jar"}
    for field, required in expected.items():
        actual = pom.findtext(MAVEN + field, "jar" if field == "packaging" else None)
        if actual != required:
            raise ValueError(f"declares {field}={actual!r}, expected {required!r}")


if __name__ == "__main__":
    module, version = sys.argv[1:]
    path = Path("modules") / module / "pom.xml"
    try:
        check(ET.parse(path).getroot(), module, version)
    except (ValueError, OSError, ET.ParseError) as error:
        sys.exit(f"{path}: {error}")
