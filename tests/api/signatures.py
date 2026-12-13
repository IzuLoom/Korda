"""Compare the compiled API to the published declaration catalog."""

from __future__ import annotations

import re


def split(text):
    depth, start, parts = 0, 0, []
    for index, char in enumerate(text):
        if char in "<([":
            depth += 1
        elif char in ">)]":
            depth -= 1
        elif char == "," and depth == 0:
            parts.append(text[start:index].strip())
            start = index + 1
    if text[start:].strip():
        parts.append(text[start:].strip())
    return parts


JAVA_TYPES = {
    "java.io": ("InputStream", "OutputStream"),
    "java.lang": ("AutoCloseable", "Boolean", "Exception", "Integer", "InterruptedException", "Long",
                  "Object", "RuntimeException", "String", "Throwable"),
    "java.math": ("BigDecimal", "BigInteger"),
    "java.net": ("URI",),
    "java.nio.charset": ("CharacterCodingException", "Charset"),
    "java.nio.file": ("Path",),
    "java.time": ("Duration",),
    "java.util": ("List", "Map", "Optional"),
    "java.util.concurrent": ("CompletionStage", "TimeoutException"),
}
PACKAGES = {"io.github.izuloom.korda.mxc", "io.github.izuloom.korda.mxc.config",
            "io.github.izuloom.korda.mxc.dev"}


def compiled_rows(catalog, output):
    aliases = {package + "." + name: name for package, names in JAVA_TYPES.items() for name in names}
    for symbol in catalog["symbols"]:
        if symbol["kind"] == "type":
            owner = symbol["owner"]
            package = max((p for p in PACKAGES if owner.startswith(p + ".")), key=len)
            aliases[owner] = owner[len(package) + 1:]
    pattern = re.compile(r"(?<![\w.])(?:" + "|".join(map(re.escape, sorted(aliases, key=len, reverse=True)))
                         + r")(?![\w.])")
    rows = set()
    for line in output.splitlines():
        if "|" not in line:
            continue
        kind, owner, declaration = line.split("|", 2)
        declaration = declaration.replace("@org.jspecify.annotations.Nullable()", "@Nullable")
        declaration = pattern.sub(lambda match: aliases[match.group()], declaration)
        rows.add("|".join([kind, owner, declaration]))
    return rows


def expected_rows(catalog):
    rows = set()
    for symbol in catalog["symbols"]:
        owner, kind, signature = symbol["owner"], symbol["kind"], symbol["signature"]
        if kind in ("constructor", "method"):
            head, rest = signature.split("(", 1)
            arguments, tail = rest.split(")", 1)
            parameters = ", ".join(part.rsplit(" ", 1)[0] for part in split(arguments))
            signature = head + "(" + parameters + ")" + tail
        rows.add("|".join([kind, owner, signature]))
    return rows
