"""Independent Draft7 oracle cases for every fixed source coverage row."""

from __future__ import annotations

import copy
import importlib.util
import json
from pathlib import Path

from jsonschema import Draft7Validator


def resolve(root, pointer):
    value = root
    for part in pointer.removeprefix("#/").split("/") if pointer != "#" else []:
        part = part.replace("~1", "/").replace("~0", "~")
        value = value[int(part)] if isinstance(value, list) else value[part]
    return value


def example(node, root, depth=0):
    if depth > 20 or isinstance(node, bool):
        return None
    if "$ref" in node:
        return example(resolve(root, node["$ref"]), root, depth + 1)
    if "const" in node:
        return node["const"]
    if "enum" in node:
        return node["enum"][0]
    if "oneOf" in node:
        return example(node["oneOf"][0], root, depth + 1)
    typ = node.get("type")
    if isinstance(typ, list):
        typ = next((t for t in typ if t != "null"), "null")
    if typ == "object" or "properties" in node or "required" in node:
        return {name: example(node.get("properties", {}).get(name, {}), root, depth + 1)
                for name in node.get("required", [])}
    if typ == "array":
        return [example(node.get("items", {}), root, depth + 1) for _ in range(node.get("minItems", 0))]
    if typ == "string":
        pattern = node.get("pattern", "")
        if "36" in str(node) and pattern:
            return "01234567-89ab-cdef-0123-456789abcdef"
        if pattern:
            for candidate in ["internetClient", "localhost/image", "abc", "x", "s", "127.0.0.1"]:
                if Draft7Validator(node).is_valid(candidate):
                    return candidate
        return "x" * max(1, node.get("minLength", 0))
    if typ in ("number", "integer"):
        return max(0, node.get("minimum", 0))
    if typ == "boolean":
        return False
    return None


def historical(version):
    """Reuse the reviewed 191-case specification against the actual SDK validator."""
    base = {"version": version, "containment": "bubblewrap", "process": {"commandLine": "echo probe"}}
    cases = []
    def add(label, value, entry="#"):
        cases.append((label, entry, value))
    def mutate(label, key, value):
        body = copy.deepcopy(base)
        body[key] = value
        add(label, body)
    add("minimal", base)
    add("default-containment", {key: value for key, value in base.items() if key != "containment"})
    for value in [{}, None, True, 1, [], "request"]:
        add("wrong-root", value)
    for key in ["version", "process"]:
        add("missing-" + key, {name: value for name, value in base.items() if name != key})
    for label, key, value in [("wrong-version", "version", "other"), ("unknown-root", "unknown", 1),
            ("unknown-containment", "containment", "unknown"), ("null-process", "process", None),
            ("empty-process", "process", {}), ("empty-command", "process", {"commandLine": ""}),
            ("unicode", "process", {"commandLine": "🙂"}), ("lxc", "containment", "lxc"),
            ("lifecycle-unknown", "phase", "unknown")]:
        mutate(label, key, value)
    for value in [-1, 0, 1, 1.0, 1.5, 4294967295, 4294967296, True, None, "1"]:
        mutate("timeout", "process", {"commandLine": "echo probe", "timeout": value})
    for value in [[], ["A=B"], [1], None, {"A": "B"}]:
        mutate("env", "process", {"commandLine": "echo probe", "env": value})
    for value in [0, 1, 65535, 65536, 1.5, True, "443"]:
        add("port", {"port": value}, "#/definitions/NetworkPort")
    for value in [{"ports": []}, {"ports": [{}]}, {"to": []}, {}, {"unknown": 1}]:
        add("network-rule", value, "#/definitions/NetworkRule")
    for value in ["", "s", "S", "\\", "internetClient", "learningModeLogging", "s,s", "🙂", "s\n"]:
        add("capability", value, "#/definitions/ProcessContainerCapability")
    mutate("missing-network", "containment", "isolation_session")
    add("stop", {"version": version, "phase": "stop", "sandboxId": "probe"})
    add("stop-extra", {**base, "phase": "stop", "sandboxId": "probe"})
    if version != "1.1.0-alpha":
        mutate("dev-in-stable", "microvm", {"image": "localhost/image"})
    else:
        for value in ["01234567-89ab-cdef-0123-456789abcdef", "x1234567-89ab-cdef-0123-456789abcdef",
                      "01234567-89ab-cdef-0123-456789abcdef\n", "🙂" * 36, "", 1]:
            add("guid", value, "#/definitions/W365AgentsGuid")
        for value in ["localhost/image", "example.com/image:tag", "localhost:5000/image", "image", "", "a/b", "localhost/image\n"]:
            add("image", value, "#/definitions/ImageReference")
        mutate("microvm-on-bwrap", "microvm", {"image": "localhost/image"})
        mutate("microvm-without-field", "containment", "microvm")
    return cases


def generate(root: Path, upstream: Path, output: Path):
    generator_path = root / "eng/generate/schema/generate.py"
    spec = importlib.util.spec_from_file_location("schema_generator", generator_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    mapping = json.loads((generator_path.parent / "schema-mapping.json").read_text())
    checks, coverage = [], []
    historical_counts = []
    pool = [None, True, False, 0, 1, -1, 0.5, "", "x", "unknown", [], [None], {}, {"unknown": 1}]
    for version, (kind, _) in module.SCHEMAS.items():
        schema = json.loads((upstream / "schemas" / kind / f"mxc-config.schema.{version}.json").read_bytes())
        Draft7Validator.check_schema(schema)
        validator = Draft7Validator(schema)
        compiler = module.Compiler(schema)
        class_name = "Schema" + version.replace(".", "_").replace("-", "_")
        def add(label, entry, value, expected=None):
            fragment = resolve(schema, entry)
            oracle = validator.evolve(schema=fragment).is_valid(value)
            if expected is not None and expected != oracle:
                raise AssertionError(f"Oracle construction mismatch {label}")
            checks.append((version + ":" + label, class_name, compiler.ids[entry], value, oracle))
            return oracle
        old = historical(version)
        passed = sum(add(label, entry, value) for label, entry, value in old)
        historical_counts.append((len(old), passed))
        for row in mapping["entries"]:
            if not row["source_id"].startswith(version + "#"):
                continue
            entry = row["source_id"][len(version):]
            literal = None
            if "/enum/" in entry:
                literal = resolve(schema, entry)
                entry = entry.rsplit("/enum/", 1)[0]
            fragment = resolve(schema, entry)
            oracle = validator.evolve(schema=fragment)
            candidates = [literal] if "/enum/" in row["source_id"] else [example(fragment, schema)]
            candidates += pool
            positive = next((value for value in candidates if oracle.is_valid(value)), ...)
            if positive is ...:
                raise AssertionError(f"No positive coverage case for {row['source_id']}")
            add(row["source_id"] + ":positive", entry, positive, True)
            negative = next((value for value in pool if not oracle.is_valid(value)), ...)
            if negative is not ...:
                add(row["source_id"] + ":negative", entry, negative, False)
            coverage.append({"source_id": row["source_id"], "positive": True,
                             "negative": negative is not ...,
                             "negative_disposition": "rejected" if negative is not ... else "unconstrained annotation accepts every JSON type"})
    if historical_counts != [(59, 22), (59, 22), (73, 26)]:
        raise AssertionError(f"Historical independent corpus drift: {historical_counts}")
    output.mkdir(parents=True, exist_ok=True)
    stable_checks = [(label, "StableSchema", method, value, accepted)
                     for label, _, method, value, accepted in checks if label.startswith("1.0.0:")]
    sources = [
        write_suite(output, "io.github.izuloom.korda.mxc.dev.internal.schema", "GeneratedCorpus", checks),
        write_suite(output, "io.github.izuloom.korda.mxc.internal.json", "StableCorpus", stable_checks),
    ]
    (output / "coverage.json").write_text(json.dumps(coverage, indent=2) + "\n")
    print(f"Schema oracle: {len(coverage)} rows, 191 historical cases, {len(stable_checks)} stable comparisons")
    return sources


def write_suite(output, package, name, checks):
    source = [f"package {package};", "import io.github.izuloom.korda.mxc.config.JsonValue;",
              f"public final class {name} {{", f"private {name}() {{}}",
              "private static void check(boolean actual, boolean expected, String id) { if (actual != expected) throw new AssertionError(id); }",
              "public static void main(String[] args) {"]
    for batch in range((len(checks) + 79) // 80):
        source.append(f"batch{batch}();")
    source += [f'System.out.println("{name}: {len(checks)} comparisons");', "}"]
    for batch, start in enumerate(range(0, len(checks), 80)):
        source.append(f"private static void batch{batch}() {{")
        for label, cls, method, value, expected in checks[start:start + 80]:
            encoded = json.dumps(json.dumps(value, ensure_ascii=True, separators=(",", ":")), ensure_ascii=True)
            source.append(f"check({cls}.{method}(JsonValue.parse({encoded})), {str(expected).lower()}, {json.dumps(label)});")
        source.append("}")
    source.append("}")
    path = output / (name + ".java")
    path.write_text("\n".join(source) + "\n")
    return path


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    generate(Path(__file__).resolve().parents[2], args.upstream, args.output)
