#!/usr/bin/env python3
"""Compile the pinned draft-07 schemas into private, static Java validators."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
PIN = "c66201839d63cae2239db5e92f1f1d6076cf5181"
SCHEMAS = {
    "0.9.0-alpha": ("stable", "b5839fea7c6fa50aa829c2ebcfb4d8097f4da3693652129a218ccd41d582a7ea"),
    "1.0.0": ("stable", "207254fa94966a800fa70f01a2da73ae813d27fe8847200c92f4dd0e219649c2"),
    "1.1.0-alpha": ("dev", "f897524e847d9798d5d95e1005f8871d3c8460872232da5ee916cfba2a49cffd"),
}
ANNOTATIONS = {"$schema", "$id", "title", "description", "$comment", "definitions"}
ASSERTIONS = {"$ref", "type", "properties", "additionalProperties", "required", "items", "minItems",
              "minLength", "maxLength", "minimum", "maximum", "pattern", "enum", "const", "allOf",
              "oneOf", "not", "if", "then", "else"}


# The pinned expressions were compared to Draft7Validator with these definition
# contexts. A new location or spelling requires its own dialect-equivalence cases.
PATTERN_SHA256 = {
    "#/definitions/ProcessContainerCapability": "325a4c52c5c271669353a73ef8acb55bb5160bbb49f7e6d983f1781724314a54",
    "#/definitions/ImageReference": "fde94b69898cbbd744ea936610a992f31cdcad8dc52fa76e4d42e2ffcfb6c420",
    "#/definitions/W365AgentsGuid": "f24a5bf995f39252116f6d7c6d019f8587657fe3076ecf8816dc0fcc4c1f8736",
}


def quoted(value):
    return json.dumps(value, ensure_ascii=True)


def pointer_child(parent, key):
    return parent + "/" + str(key).replace("~", "~0").replace("/", "~1")


class Compiler:
    def __init__(self, schema):
        self.schema = schema
        self.nodes = {}
        self.collect(schema, "#")
        self.ids = {pointer: f"n{index}" for index, pointer in enumerate(sorted(self.nodes))}

    def collect(self, node, pointer):
        if not isinstance(node, (dict, bool)):
            raise ValueError(f"Expected a schema at {pointer}")
        self.nodes[pointer] = node
        if isinstance(node, bool):
            return
        unknown = set(node) - ANNOTATIONS - ASSERTIONS
        if unknown:
            raise ValueError(f"Unknown assertion at {pointer}: {sorted(unknown)}")
        if "pattern" in node:
            digest = hashlib.sha256(node["pattern"].encode("utf-8")).hexdigest()
            if digest != PATTERN_SHA256.get(pointer):
                raise ValueError(f"Unreviewed regular expression at {pointer}")
        for name in ("definitions", "properties"):
            for key, child in node.get(name, {}).items():
                self.collect(child, pointer_child(pointer_child(pointer, name), key))
        for name in ("allOf", "oneOf"):
            for index, child in enumerate(node.get(name, [])):
                self.collect(child, pointer_child(pointer_child(pointer, name), index))
        for name in ("additionalProperties", "items", "not", "if", "then", "else"):
            if name in node:
                self.collect(node[name], pointer_child(pointer, name))

    def call(self, pointer, value="value"):
        if pointer not in self.ids:
            raise ValueError(f"Unresolved local reference {pointer}")
        return f"{self.ids[pointer]}({value})"

    def literal(self, value):
        if value is None:
            return "JsonValue.NullValue.INSTANCE"
        if isinstance(value, bool):
            return f"new JsonValue.BooleanValue({str(value).lower()})"
        if isinstance(value, str):
            return f"new JsonValue.StringValue({quoted(value)})"
        if isinstance(value, (int, float)):
            return f"new JsonValue.NumberValue(new BigDecimal({quoted(str(value))}))"
        raise ValueError("The pinned enum/const subset only uses scalar values")

    def method(self, pointer):
        node = self.nodes[pointer]
        lines = [f"    static boolean {self.ids[pointer]}(JsonValue value) {{"]
        add = lambda line: lines.append("        " + line)
        if isinstance(node, bool):
            add(f"return {str(node).lower()};")
        elif "$ref" in node:
            ref = node["$ref"]
            if not ref.startswith("#/definitions/"):
                raise ValueError(f"Unsupported reference {ref}")
            # Draft-07 ignores all siblings of $ref.
            add(f"return {self.call(ref)};")
        else:
            if "type" in node:
                types = node["type"] if isinstance(node["type"], list) else [node["type"]]
                names = {"object": "ObjectValue", "array": "ArrayValue", "string": "StringValue",
                         "number": "NumberValue", "boolean": "BooleanValue", "null": "NullValue"}
                conditions = []
                for typ in types:
                    if typ == "integer":
                        conditions.append("value instanceof JsonValue.NumberValue n && integral(n.value())")
                    elif typ in names:
                        conditions.append(f"value instanceof JsonValue.{names[typ]}")
                    else:
                        raise ValueError(f"Unknown type {typ}")
                add("if (!(" + " || ".join("(" + c + ")" for c in conditions) + ")) return false;")
            for keyword in ("const", "enum"):
                if keyword in node:
                    values = [node[keyword]] if keyword == "const" else node[keyword]
                    add("if (!(" + " || ".join("value.equals(" + self.literal(v) + ")" for v in values) + ")) return false;")
            if any(k in node for k in ("properties", "additionalProperties", "required")):
                add("if (value instanceof JsonValue.ObjectValue object) {")
                for key in node.get("required", []):
                    add(f"    if (!object.values().containsKey({quoted(key)})) return false;")
                for key in node.get("properties", {}):
                    child = pointer_child(pointer_child(pointer, "properties"), key)
                    add(f"    if (object.values().containsKey({quoted(key)}) && !{self.call(child, 'object.values().get('+quoted(key)+')')}) return false;")
                if "additionalProperties" in node:
                    names = ", ".join(quoted(k) for k in node.get("properties", {}))
                    add(f"    for (var entry : object.values().entrySet()) if (!Set.of({names}).contains(entry.getKey()) && !{self.call(pointer_child(pointer, 'additionalProperties'), 'entry.getValue()')}) return false;")
                add("}")
            if "items" in node or "minItems" in node:
                add("if (value instanceof JsonValue.ArrayValue array) {")
                if "minItems" in node:
                    add(f"    if (array.values().size() < {node['minItems']}) return false;")
                if "items" in node:
                    add(f"    for (JsonValue child : array.values()) if (!{self.call(pointer_child(pointer, 'items'), 'child')}) return false;")
                add("}")
            if any(k in node for k in ("minLength", "maxLength", "pattern")):
                add("if (value instanceof JsonValue.StringValue string) {")
                if "minLength" in node or "maxLength" in node:
                    add("    int length = string.value().codePointCount(0, string.value().length());")
                    if "minLength" in node:
                        add(f"    if (length < {node['minLength']}) return false;")
                    if "maxLength" in node:
                        add(f"    if (length > {node['maxLength']}) return false;")
                if "pattern" in node:
                    add(f"    if (!{self.ids[pointer]}Pattern.matcher(string.value()).find()) return false;")
                add("}")
            if "minimum" in node or "maximum" in node:
                add("if (value instanceof JsonValue.NumberValue number) {")
                for key, operator in (("minimum", "<"), ("maximum", ">")):
                    if key in node:
                        add(f"    if (number.value().compareTo(new BigDecimal({quoted(str(node[key]))})) {operator} 0) return false;")
                add("}")
            if "allOf" in node:
                for index, _ in enumerate(node["allOf"]):
                    add(f"if (!{self.call(pointer_child(pointer_child(pointer, 'allOf'), index))}) return false;")
            if "oneOf" in node:
                add("int alternatives = 0;")
                for index, _ in enumerate(node["oneOf"]):
                    add(f"if ({self.call(pointer_child(pointer_child(pointer, 'oneOf'), index))}) alternatives++;")
                add("if (alternatives != 1) return false;")
            if "not" in node:
                add(f"if ({self.call(pointer_child(pointer, 'not'))}) return false;")
            if "if" in node:
                yes = self.call(pointer_child(pointer, "then")) if "then" in node else "true"
                no = self.call(pointer_child(pointer, "else")) if "else" in node else "true"
                add(f"if (!({self.call(pointer_child(pointer, 'if'))} ? {yes} : {no})) return false;")
            add("return true;")
        lines.append("    }")
        return "\n".join(lines)

    def source(self, package, name):
        parts = [f"package {package};", "import io.github.izuloom.korda.mxc.config.JsonValue;",
                 "import java.math.BigDecimal;", "import java.math.BigInteger;", "import java.util.Set;",
                 "import java.util.regex.Pattern;", "/** Generated from original, SHA-256-verified MXC schema bytes. */",
                 f"final class {name} {{", f"    private {name}() {{}}",
                 "    static void validate(JsonValue value) {",
                 f"        if (!{self.call('#')}) throw new IllegalArgumentException(\"Exact schema validation failed\");", "    }",
                 "    private static boolean integral(BigDecimal value) {",
                 "        if (value.scale() <= 0 || value.signum() == 0) return true;",
                 "        BigInteger coefficient = value.unscaledValue();",
                 "        long scale = value.scale();",
                 "        while (scale > 0) {",
                 "            BigInteger[] pair = coefficient.divideAndRemainder(BigInteger.TEN);",
                 "            if (pair[1].signum() != 0) return false;",
                 "            coefficient = pair[0]; scale--;", "        }", "        return true;", "    }"]
        for pointer, node in self.nodes.items():
            if isinstance(node, dict) and "pattern" in node and "$ref" not in node:
                parts.append(f"    private static final Pattern {self.ids[pointer]}Pattern = Pattern.compile({quoted(node['pattern'])});")
        parts.extend(self.method(pointer) for pointer in sorted(self.nodes))
        parts.append("}")
        return "\n".join(parts) + "\n"


def generate(upstream, output):
    mapping = json.loads((Path(__file__).parent / "schema-mapping.json").read_text())
    if mapping["upstream_commit"] != PIN:
        raise ValueError("Schema mapping is bound to a different source commit")
    expected = {row["source_id"]: row for row in mapping["entries"]}
    if len(expected) != len(mapping["entries"]):
        raise ValueError("Duplicate source IDs in schema mapping")
    actual = set()
    receipt = {"upstream_commit": PIN, "schemas": [], "coverage": []}
    for version, (kind, digest) in SCHEMAS.items():
        path = upstream / "schemas" / kind / f"mxc-config.schema.{version}.json"
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"Schema source hash mismatch: {path}")
        schema = json.loads(data)
        compiler = Compiler(schema)
        targets = [("mxc-schema-dev", "io.github.izuloom.korda.mxc.dev.internal.schema", "Schema" + version.replace(".", "_").replace("-", "_"))]
        if version == "1.0.0":
            targets.append(("mxc-schema", "io.github.izuloom.korda.mxc.internal.json", "StableSchema"))
        for root, package, name in targets:
            target = output / "generated-sources" / root / Path(package.replace(".", "/")) / (name + ".java")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(compiler.source(package, name))
        receipt["schemas"].append({"version": version, "sha256": digest, "nodes": len(compiler.nodes)})
        for name, definition in schema["definitions"].items():
            pointers = ["#/definitions/" + name]
            pointers += [pointer_child(pointers[0] + "/properties", prop) for prop in definition.get("properties", {})]
            definition_pointer = pointers[0]
            for node_pointer, node in compiler.nodes.items():
                if node_pointer == definition_pointer or node_pointer.startswith(definition_pointer + "/"):
                    if isinstance(node, dict):
                        pointers += [pointer_child(node_pointer + "/enum", index) for index, _ in enumerate(node.get("enum", []))]
            for pointer in pointers:
                source_id = version + pointer
                actual.add(source_id)
                node_pointer = pointer.rsplit("/enum/", 1)[0] if "/enum/" in pointer else pointer
                if source_id not in expected or not expected[source_id]["java_symbols"]:
                    raise ValueError(f"Unmapped schema row: {source_id}")
                receipt["coverage"].append({
                    **expected[source_id],
                    "validators": [f"{package}.{name}.{compiler.ids[node_pointer]}" for _, package, name in targets],
                })
    if actual != expected.keys() or len(actual) != 785:
        raise ValueError(f"Unmapped schema rows: missing={sorted(actual - expected.keys())}, stale={sorted(expected.keys() - actual)}")
    codec = output / "generated-sources/mxc-schema/io/github/izuloom/korda/mxc/internal/json/GeneratedRequestCodec.java"
    codec.write_text((Path(__file__).parent / "codec.java.in").read_text())
    package = "io.github.izuloom.korda.mxc.dev.internal.schema"
    cohort_rows = [{"version": version, "sha256": row[1]} for version, row in sorted(SCHEMAS.items())]
    cohort = hashlib.sha256(json.dumps(cohort_rows, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode("utf-8")).hexdigest()
    if cohort != "34ec6be35a4ceec032e8ed28f214cc415e760488b3af01e122a938152fd02809":
        raise ValueError("Schema cohort differs from the reviewed identity")
    wrapper = output / "generated-sources/mxc-schema-dev" / Path(package.replace(".", "/")) / "DevSchemaValidation.java"
    wrapper.write_text(f'''package {package};
import io.github.izuloom.korda.mxc.config.JsonValue;
/** Entry point for the same-module Dev facade, never exported by JPMS. */
public final class DevSchemaValidation {{
    /** SHA-256 identity of the version-sorted original schema hash array. */
    public static final String SCHEMA_SHA256 = "{cohort}";
    private DevSchemaValidation() {{}}
    /**
     * Validates the exact request against its pinned draft-07 schema.
     * @param value immutable request object
     * @param version exact supported schema version
     * @throws IllegalArgumentException if the version or request is invalid
     */
    public static void validate(JsonValue value, String version) {{
        switch (version) {{
            case "0.9.0-alpha" -> Schema0_9_0_alpha.validate(value);
            case "1.0.0" -> Schema1_0_0.validate(value);
            case "1.1.0-alpha" -> Schema1_1_0_alpha.validate(value);
            default -> throw new IllegalArgumentException("Unregistered exact schema version");
        }}
    }}
}}
''')
    receipt_path = output / "schema-generation.json"
    receipt_path.write_text(json.dumps(receipt, sort_keys=True, indent=2) + "\n")
    print(f"Generated stable and three exact Dev validators; mapped {len(actual)} schema rows")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", type=Path, default=os.environ.get("MXC_UPSTREAM_SOURCE"))
    parser.add_argument("--output-root", type=Path, default=ROOT / "modules/mxc/target")
    args = parser.parse_args()
    if args.upstream is None:
        parser.error("--upstream or MXC_UPSTREAM_SOURCE must identify the pinned source checkout")
    generate(Path(args.upstream), args.output_root)


if __name__ == "__main__":
    main()
