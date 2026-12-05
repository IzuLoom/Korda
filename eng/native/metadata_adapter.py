#!/usr/bin/env python3
"""Supply the checked production Cargo graph to cargo-cyclonedx only."""
import json
import os
from pathlib import Path
import subprocess
import sys

if len(sys.argv) > 1 and sys.argv[1] == "metadata":
    view = Path(os.environ["MXC_CARGO_METADATA_VIEW"])
    record = json.loads(view.read_text())
    arguments = sys.argv[2:]
    for option, expected in (("--manifest-path", record["manifestPath"]),
                             ("--filter-platform", record["targetTriple"])):
        if option not in arguments or arguments[arguments.index(option) + 1] != expected:
            raise SystemExit("Unmatched SBOM metadata invocation: " + option)
    if "--all-features" in arguments or "--features" in arguments or "--no-default-features" in arguments:
        raise SystemExit("Unreviewed native feature override")
    print(json.dumps(record["metadata"], separators=(",", ":")))
else:
    raise SystemExit(subprocess.call([os.environ["MXC_REAL_CARGO"], *sys.argv[1:]]))
