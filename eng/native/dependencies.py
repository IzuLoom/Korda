"""Select and retain the real target-specific production dependency closure."""
from __future__ import annotations

import json
from pathlib import Path
import re

from source import command, PINS, sha256


RETAINED_LICENSES = {
    ("flatbuffers", "25.12.19"): (
        "7e163021e59cca4f8e1e35a7c828b5c6b7915953", "flatbuffers-25.12.19/LICENSE",
        "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
    ),
    ("tracelogging", "1.2.4"): (
        "bdd914bd827ff6b9d6d65972d622834fdf04518a", "tracelogging/LICENSE",
        "7dc541691bf807a74bf7c1090662712af131571f9be8fb8a6f6c1e6dbfbe2fbb",
    ),
    ("tracelogging_macros", "1.2.3"): (
        "4d3c8b02da568d34daf977db7052a819ab4b18ec", "tracelogging/LICENSE",
        "7dc541691bf807a74bf7c1090662712af131571f9be8fb8a6f6c1e6dbfbe2fbb",
    ),
}


def production_metadata(source: Path, target: str) -> tuple[dict, list[dict]]:
    manifest = source / "src/ffi/mxc_ffi/Cargo.toml"
    metadata = json.loads(command(["cargo", "metadata", "--manifest-path", str(manifest),
        "--format-version", "1", "--filter-platform", target, "--locked", "--offline"]))
    tree = command(["cargo", "tree", "--manifest-path", str(manifest), "--locked", "--offline",
                    "--target", target, "--prefix", "depth", "--edges", "normal",
                    "--format", "{p}|{f}", "--no-dedupe"])
    packages = {}
    for package in metadata["packages"]:
        key = (package["name"], package["version"])
        if key in packages:
            raise RuntimeError("Ambiguous native dependency identity: " + str(key))
        packages[key] = package
    active = set()
    edges = {}
    features = {}
    stack = []
    for line in tree.splitlines():
        match = re.fullmatch(r"(\d+)([A-Za-z0-9_-]+) v([^ |]+)(?: [^|]*)?\|(.*)", line)
        if not match:
            raise RuntimeError("Unrecognized cargo tree row: " + line)
        depth, name, version, flags = match.groups()
        depth = int(depth)
        identity = packages[(name, version)]["id"]
        active.add(identity)
        edges.setdefault(identity, set())
        features.setdefault(identity, set()).update(filter(None, flags.split(",")))
        if depth:
            if depth > len(stack):
                raise RuntimeError("Malformed Cargo dependency depth")
            edges[stack[depth - 1]].add(identity)
        stack[depth:] = [identity]
    ffi = packages[("mxc_ffi", PINS["nativeVersion"])]["id"]
    selected = [p for p in metadata["packages"] if p["id"] in active]
    # Stable logical path identities preserve the actual source cohort without host paths.
    replacements = {p["id"]: "path+file:///mxc/" + Path(p["manifest_path"]).parent.relative_to(source).as_posix()
                    + "#" + p["version"] for p in selected if p["source"] is None}
    remap = lambda identity: replacements.get(identity, identity)
    nodes = []
    for node in metadata["resolve"]["nodes"]:
        identity = node["id"]
        if identity not in active:
            continue
        available = {dep["pkg"] for dep in node["deps"]}
        if not edges[identity] <= available:
            raise RuntimeError("Production tree edge is absent from immutable Cargo metadata")
        node = dict(node)
        node["id"] = remap(identity)
        node["dependencies"] = sorted(remap(value) for value in edges[identity])
        deps = []
        for original in node["deps"]:
            if original["pkg"] not in edges[identity]:
                continue
            dep = dict(original)
            dep["pkg"] = remap(dep["pkg"])
            dep["dep_kinds"] = [kind for kind in dep["dep_kinds"] if kind["kind"] is None]
            if not dep["dep_kinds"]:
                raise RuntimeError("Normal production edge has no normal Cargo dependency kind")
            deps.append(dep)
        node["deps"] = deps
        node["features"] = sorted(features[identity])
        nodes.append(node)
    for package in selected:
        package["id"] = remap(package["id"])
    metadata["packages"] = selected
    metadata["resolve"] = {"nodes": nodes, "root": remap(ffi)}
    metadata["workspace_members"] = [remap(ffi)]
    metadata["workspace_default_members"] = [remap(ffi)]
    return metadata, selected


def collect_notices(source: Path, runtime_root: Path, packages: list[dict]) -> tuple[list, list]:
    files, licenses = [], []
    for package in sorted(packages, key=lambda p: (p["name"], p["version"])):
        expression = package.get("license")
        if not expression:
            raise RuntimeError("Native dependency has no verified license expression: " + package["name"])
        # Cargo's historical dual-license slash means OR; SPDX uses the word.
        expression = expression.replace("/", " OR ")
        directory = Path(package["manifest_path"]).parent
        retained = RETAINED_LICENSES.get((package["name"], package["version"]))
        if package["name"] in {"mxc_ffi", "mxc-sdk"}:
            notices = [source / "LICENSE.md"]
        elif retained:
            commit, path, digest = retained
            identity = json.loads((directory / ".cargo_vcs_info.json").read_text())
            if identity["git"]["sha1"] != commit:
                raise RuntimeError("Notice source identity changed: " + package["name"])
            notice = Path(__file__).parent / "notices" / path
            if sha256(notice) != digest:
                raise RuntimeError("Retained license hash changed: " + package["name"])
            notices = [notice]
        else:
            notices = [p for p in directory.iterdir() if p.is_file()
                       and re.match(r"(?i)^(license|licence|copying|notice)([._-].*)?$", p.name)]
            if package.get("license_file"):
                candidate = directory / package["license_file"]
                if candidate not in notices:
                    notices.append(candidate)
        if not notices:
            raise RuntimeError("Native dependency has no retained notice text: " + package["name"])
        relative = f"licenses/{package['name']}-{package['version']}.txt"
        content = "\n\n".join("--- " + p.name + " ---\n" + p.read_text(encoding="utf-8")
                              for p in sorted(notices)) + "\n"
        destination = runtime_root / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(content.encode("utf-8"))
        files.append({"path": relative, "role": "notice", "sha256": sha256(destination), "executable": False})
        url = package.get("repository") or "https://crates.io/crates/" + package["name"] + "/" + package["version"]
        if url.startswith("http://"):
            url = "https://" + url[7:]
        if not url.startswith("https://"):
            raise RuntimeError("Native notice source URL is not HTTPS: " + url)
        licenses.append({"component": package["name"], "version": package["version"],
                         "licenseExpression": expression, "noticePath": relative, "sourceUrl": url})
    return files, licenses
