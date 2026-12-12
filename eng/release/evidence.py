"""Validate the evidence transferred between MXC release jobs."""

from datetime import datetime, timezone
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/native"))
from runtimes import LINUX, MACOS, WINDOWS
from sbom import validate_schema
from source import PINS

HOSTS = {LINUX: ("Linux", {"amd64", "x86_64"}),
         MACOS: ("Darwin", {"arm64", "aarch64"}),
         WINDOWS: ("Windows", {"amd64", "x86_64"})}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_host(runtime, system, machine):
    expected_system, cpus = HOSTS[runtime]
    require(system == expected_system and machine.lower() in cpus, "Receipt came from a mismatched host: " + runtime)


def validate_sbom(bom, epoch, subject, name):
    validate_schema(bom)
    timestamp = datetime.fromtimestamp(epoch, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    require(bom["specVersion"] == "1.6" and "serialNumber" not in bom
            and bom["metadata"]["timestamp"] == timestamp
            and all(bom["metadata"]["component"].get(key) == value for key, value in subject.items()),
            "SBOM subject, format or source timestamp differs: " + name)


def validate_native_evidence(runtime, *, version, commit, epoch, record, inventory, provenance, metadata, bom):
    host = provenance["host"]
    check_host(runtime, host["system"], host["machine"])
    keys = {"runtimeId": runtime, "targetTriple": PINS["targets"][runtime], "sourceDateEpoch": epoch,
            "productionPackages": len(metadata["packages"]), "upstreamCommit": PINS["upstreamCommit"]}
    identity = {**keys, "productCommit": commit, "sdkVersion": version, "matchingCpuExecution": True,
                "manifestSha256": record["manifestSha256"], "nativeFeatures": PINS["nativeFeatures"]}
    require(all(provenance[key] == value for key, value in identity.items()) and provenance["matchingCpuExecution"] is True,
            "Native producer did not build this source and version on the matching host: " + runtime)
    smoke = provenance["nativeSmoke"]
    layout = provenance["nativeLayout"]
    binary = provenance[{LINUX: "elf", MACOS: "machO", WINDOWS: "pe"}[runtime]]
    require((smoke["version"], smoke["malformedSpawnIterations"], layout["structures"], layout["offsets"])
            == (PINS["nativeVersion"], 64, 5, 20)
            and layout["nativeLibrarySha256"] == binary["sha256"] == record["nativeSha256"],
            "Native C ABI evidence is incomplete: " + runtime)
    reproduction = provenance["reproducibility"]
    require(reproduction["status"] == "passed" and reproduction["runtimeId"] == runtime
            and reproduction["sourceDateEpoch"] == epoch and reproduction["upstreamCommit"] == PINS["upstreamCommit"]
            and reproduction["comparedFiles"] == len(inventory) and reproduction["referenceInventory"] == inventory
            and len(reproduction["rounds"]) == 2 and all(row["inventory"] == inventory for row in reproduction["rounds"]),
            "Repeat native builds differ from the embedded native bytes: " + runtime)
    sbom = provenance["sbom"]
    require(all(sbom[key] == value for key, value in keys.items()) and sbom["sha256"] == record["sbomSha256"]
            and sbom["tool"]["sourceCommit"] == PINS["sbom"]["sourceCommit"]
            and {"name": "cdx:rustc:sbom:target:triple", "value": record["targetTriple"]} in bom["metadata"]["properties"],
            "Native SBOM and producer describe different source or target bytes: " + runtime)
    validate_sbom(bom, epoch, {"name": "mxc_ffi", "version": PINS["nativeVersion"], "type": "library"}, runtime)
    components = [bom["metadata"]["component"], *bom["components"]]
    require(sorted((row["bom-ref"], row["name"], row["version"]) for row in components)
            == sorted((row["id"], row["name"], row["version"]) for row in metadata["packages"])
            and sorted((row["ref"], sorted(row.get("dependsOn", []))) for row in bom["dependencies"])
            == sorted((row["id"], sorted(row["dependencies"])) for row in metadata["resolve"]["nodes"]),
            "Native SBOM differs from the production Cargo graph: " + runtime)
