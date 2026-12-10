"""Check supplied SDK identities before resolving or exercising the candidate."""

import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET
from zipfile import ZipFile

POM = "META-INF/maven/io.github.izuloom.korda/mxc/pom.xml"
RUNTIMES = "META-INF/korda-mxc/expected-runtimes.json"


def verify_candidate(jar, *, sha256=None, version=None, pom=None):
    """Return the actual JAR SHA-256 and check every explicitly supplied input."""
    with Path(jar).open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
        if sha256 is not None and sha256 != actual:
            raise ValueError("SDK JAR SHA-256 differs from the requested candidate")
        if pom is not None or version is not None:
            with ZipFile(stream) as archive:
                if archive.namelist().count(POM) != 1 or archive.namelist().count(RUNTIMES) != 1:
                    raise ValueError("Expected one embedded product POM and one runtime index")
                embedded = archive.read(POM)
                if pom is not None and Path(pom).read_bytes() != embedded:
                    raise ValueError("Supplied candidate POM differs from the embedded product POM")
                pom_version = ET.fromstring(embedded).findtext("{http://maven.apache.org/POM/4.0.0}version")
                runtime_version = json.loads(archive.read(RUNTIMES))["sdkVersion"]
                if not pom_version or pom_version != runtime_version or (version is not None and version != pom_version):
                    raise ValueError("Requested, embedded POM and runtime SDK versions disagree")
    return actual
