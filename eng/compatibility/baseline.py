#!/usr/bin/env python3
"""Read the explicitly reviewed independent ABI, schema and API identities."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
DESIGN = "810366750845a5e3d43cb3369f6d53475ff4552a"
UPSTREAM = "c66201839d63cae2239db5e92f1f1d6076cf5181"
API_IDENTITY = "17aa1f6c4191d237b67a6669e843d0f7e22c6d0dcab8347708d314b7c380261e"
ABI_IDENTITY = "6894db95891ff6f12013d855ddefadecbc75071828a2e6af99c97a99e7e87862"
SCHEMA_IDENTITY = "34ec6be35a4ceec032e8ed28f214cc415e760488b3af01e122a938152fd02809"
DISPOSITION_IDENTITY = "e48453c7e1dea45497115c443983c07c36b45fb46d73542f80c6aa4dd4b9d216"


def unique(pairs):
    value = {}
    for key, item in pairs:
        if key in value:
            raise ValueError("Duplicate JSON key: " + key)
        value[key] = item
    return value


def read_json(data):
    def invalid(value):
        raise ValueError("Non-JSON number: " + value)
    return json.loads(data, object_pairs_hook=unique, parse_constant=invalid)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True,
                      allow_nan=False).encode("utf-8")


def api_fingerprint(symbols):
    # Unlike ABI canonicalization, this recipe preserves the declared id/signature
    # key order and adds exactly one LF. Catalog symbol order is significant.
    rows = [{"id": symbol["id"], "signature": symbol["signature"]} for symbol in symbols]
    return sha256((json.dumps(rows, ensure_ascii=True, separators=(",", ":")) + "\n").encode("utf-8"))


def read_baseline():
    baseline = read_json((HERE / "baseline.json").read_bytes())
    if baseline["designCommit"] != DESIGN or baseline["upstreamCommit"] != UPSTREAM:
        raise AssertionError("Compatibility baseline must be explicitly reviewed with the pinned source")
    if api_fingerprint(baseline["symbols"]) != API_IDENTITY:
        raise AssertionError("Reviewed public declaration identity changed")
    if len(baseline["symbols"]) != 763 or len(baseline["sourceDispositions"]) != 2212:
        raise AssertionError("Incomplete public declaration or source disposition baseline")
    if sha256(canonical(baseline["sourceDispositions"])) != DISPOSITION_IDENTITY:
        raise AssertionError("Source dispositions changed without a reviewed baseline identity")
    ids = {row["id"] for row in baseline["symbols"]}
    pairs = [(row["manifest"], row["sourceId"]) for row in baseline["sourceDispositions"]]
    if len(set(pairs)) != len(pairs):
        raise AssertionError("Duplicated source disposition")
    counts = {}
    for row in baseline["sourceDispositions"]:
        counts[row["manifest"]] = counts.get(row["manifest"], 0) + 1
        if not row["disposition"] or not row["tasks"] or not row["tests"] or not row["rationale"]:
            raise AssertionError("Source row lacks an explicit reviewed implementation/test disposition")
        if row["disposition"] == "public_api" and not row["javaSymbols"]:
            raise AssertionError("Public source row has no declared Java target")
        if not set(row["javaSymbols"]).issubset(ids):
            raise AssertionError("Coverage refers to an absent public declaration")
    if counts != {"api-coverage.json": 1339, "schema-coverage.json": 785, "native-abi.json": 88}:
        raise AssertionError("Source inventory count differs from the reviewed manifests")
    return baseline


def compare_sources(root=ROOT):
    baseline = read_baseline()
    actual = read_json((root / "tests/api/declarations.json").read_bytes())["symbols"]
    expected = baseline["symbols"]
    if [(row["owner"], row["kind"], row["signature"]) for row in actual] != [
            (row["owner"], row["kind"], row["signature"]) for row in expected]:
        raise AssertionError("Public signature catalog drift requires an explicit version policy")
    abi = read_json((root / "eng/native/native-abi.json").read_bytes())
    if sha256(canonical(abi)) != ABI_IDENTITY:
        raise AssertionError("Complete ABI manifest identity changed, including annotation fields")
    by_id = {entry["id"]: entry for entry in abi["entries"]}
    for entry in baseline["sourceDispositions"]:
        if entry["manifest"] == "native-abi.json" and sha256(canonical(by_id[entry["sourceId"]])) != entry["sourceSha256"]:
            raise AssertionError("ABI source disposition no longer matches the binding manifest")
    mapping = read_json((root / "eng/generate/schema/schema-mapping.json").read_bytes())
    rows = mapping["entries"]
    actual_ids = {row["source_id"] for row in rows}
    expected_ids = {row["sourceId"] for row in baseline["sourceDispositions"] if row["manifest"] == "schema-coverage.json"}
    if actual_ids != expected_ids or len(rows) != 785:
        raise AssertionError("Schema mapping lost reviewed source coverage")
    expected_rows = {row["sourceId"]: row for row in baseline["sourceDispositions"]
                     if row["manifest"] == "schema-coverage.json"}
    for row in rows:
        reviewed = expected_rows[row["source_id"]]
        if (row["disposition"], row["java_symbols"]) != (reviewed["disposition"], reviewed["javaSymbols"]):
            raise AssertionError("Schema row disposition changed without a reviewed upgrade")
    return baseline


def schema_fingerprint(upstream, baseline):
    rows = []
    for version, entry in sorted(baseline["schemas"].items()):
        actual = sha256((upstream / entry["path"]).read_bytes())
        if actual != entry["sha256"]:
            raise AssertionError("Original upstream schema bytes changed: " + version)
        rows.append({"version": version, "sha256": actual})
    actual = sha256(canonical(rows))
    if actual != SCHEMA_IDENTITY:
        raise AssertionError("Version-sorted original-schema cohort changed")
    return actual
