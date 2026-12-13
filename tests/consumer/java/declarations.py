"""Generate exhaustive, independently compiled call sites from the reviewed catalog."""

from __future__ import annotations

import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[3]


def split(value):
    level, begin, values = 0, 0, []
    for index, char in enumerate(value):
        if char in "<([":
            level += 1
        elif char in ">)]":
            level -= 1
        elif char == "," and level == 0:
            values.append(value[begin:index].strip())
            begin = index + 1
    if value[begin:].strip():
        values.append(value[begin:].strip())
    return values


def java_type(value):
    return re.sub(r"\bT\b", "Object", value.replace("@Nullable ", ""))


def kotlin_type(value):
    nullable = value.startswith("@Nullable ")
    value = value.removeprefix("@Nullable ")
    if value.endswith("[]"):
        primitive = {"byte": "ByteArray", "int": "IntArray", "long": "LongArray", "boolean": "BooleanArray"}
        value = primitive.get(value[:-2], "Array<" + kotlin_type(value[:-2]) + ">")
    elif "<" in value:
        base, arguments = value.split("<", 1)
        value = kotlin_type(base) + "<" + ", ".join(kotlin_type(part) for part in split(arguments[:-1])) + ">"
    else:
        value = {"void": "Unit", "boolean": "Boolean", "int": "Int", "long": "Long",
                 "byte": "Byte", "Integer": "Int", "Object": "Any", "T": "Any"}.get(value, value)
    return value + ("?" if nullable else "")


def generate(java_output, kotlin_output):
    catalog = json.loads((ROOT / "tests/api/declarations.json").read_text())
    imports = ["io.github.izuloom.korda.mxc.*", "io.github.izuloom.korda.mxc.config.*",
               "io.github.izuloom.korda.mxc.dev.*", "java.time.Duration", "java.util.List",
               "java.util.Map", "java.util.Optional", "java.util.concurrent.CompletionStage",
               "java.nio.file.Path", "java.nio.charset.Charset", "java.net.URI",
               "java.io.InputStream", "java.io.OutputStream", "java.math.BigDecimal", "java.math.BigInteger"]
    java = ["package consumer;", *["import " + value + ";" for value in imports],
            "/** Every wrapper is a compile-only reference to one catalog symbol. */",
            "final class AllPublicJava {", "private AllPublicJava() {}"]
    kotlin = ["package consumer", *["import " + value for value in imports if value not in {"java.util.List", "java.util.Map"}],
              "// Compile-only references; never invoke the exhaustive fixture.",
              "internal object AllPublicKotlin {"]
    for index, symbol in enumerate(catalog["symbols"]):
        owner, signature, kind = symbol["owner"], symbol["signature"], symbol["kind"]
        receiver_type = owner + ("<Object>" if owner.endswith(".MxcOperation") else "")
        kotlin_receiver = owner + ("<Any>" if owner.endswith(".MxcOperation") else "")
        name = "symbol" + str(index).zfill(4)
        if kind == "type":
            java.append(f"static Class<?> {name}() {{ return {owner}.class; }}")
            kotlin.append(f"fun {name}(): Class<*> = {owner}::class.java")
            continue
        if kind in {"constant", "enum_constant"}:
            value_type, field = signature.removeprefix("public static final ").rsplit(" ", 1)
            java.append(f"static {java_type(value_type)} {name}() {{ return {owner}.{field}; }}")
            kotlin.append(f"fun {name}(): {kotlin_type(value_type)} = {owner}.`{field}`")
            continue
        head, arguments = signature.split("(", 1)
        arguments = arguments.split(")", 1)[0]
        parameter_types = [part.rsplit(" ", 1)[0] for part in split(arguments)]
        parameters = [f"{java_type(typ)} a{i}" for i, typ in enumerate(parameter_types)]
        kotlin_parameters = [f"a{i}: {kotlin_type(typ)}" for i, typ in enumerate(parameter_types)]
        names = ", ".join("a" + str(i) for i in range(len(parameter_types)))
        if kind == "constructor":
            returned, kotlin_returned = receiver_type, kotlin_receiver
            expression, kotlin_expression = f"new {owner}({names})", f"{owner}({names})"
        else:
            words = head.removeprefix("public ").removeprefix("static ").rsplit(" ", 1)
            returned, method = java_type(words[0]), words[1]
            kotlin_returned = kotlin_type(words[0])
            if " static " in signature:
                receiver = owner
            else:
                receiver = "receiver"
                parameters.insert(0, receiver_type + " receiver")
                kotlin_parameters.insert(0, "receiver: " + kotlin_receiver)
            expression, kotlin_expression = f"{receiver}.{method}({names})", f"{receiver}.`{method}`({names})"
        java.append(f"static {returned} {name}({', '.join(parameters)}) throws Exception {{ "
                    + ("" if returned == "void" else "return ") + expression + "; }")
        kotlin.append(f"fun {name}({', '.join(kotlin_parameters)}): {kotlin_returned} = {kotlin_expression}")
    java.append("}")
    kotlin.append("}")
    java_output.parent.mkdir(parents=True, exist_ok=True)
    kotlin_output.parent.mkdir(parents=True, exist_ok=True)
    java_output.write_text("\n".join(java) + "\n")
    kotlin_output.write_text("\n".join(kotlin) + "\n")
    return len(catalog["symbols"])
