"""Extract all executable guide sources and compile them against installed JARs."""

from __future__ import annotations

from dataclasses import dataclass
import os
from pathlib import Path
import re
import shutil
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/consumer/java"))
from support import compile_java, run


@dataclass(frozen=True)
class Example:
    source: Path
    language: str
    gate: str
    document: str

    @property
    def main(self):
        suffix = "Kt" if self.language == "kotlin" else ""
        return "docs." + self.source.stem + suffix


def extract(directory):
    examples, names = [], set()
    pattern = re.compile(r"<!-- mxc-example: (java|kotlin|xml) ([\w.-]+) (\w+) -->\s*"
                         r"```\1\n(.*?)\n```", re.S)
    for document in sorted((ROOT / "docs/consumers").glob("*.md")):
        text = document.read_text(encoding="utf-8")
        matches = list(pattern.finditer(text))
        if len(matches) != len(re.findall(r"^```(?:java|kotlin|xml)\s*$", text, re.M)):
            raise AssertionError("Executable source fence lacks extraction metadata: " + str(document))
        for match in matches:
            language, name, gate, body = match.groups()
            if name in names or gate not in {"project", "module", "support", "pure", "runtime", "backend", "pty"}:
                raise AssertionError("Duplicate or invalid documentation example: " + name)
            names.add(name)
            source = directory / name
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_text(body + "\n", encoding="utf-8")
            examples.append(Example(source, language, gate, str(document.relative_to(ROOT))))
        for unsafe in ["modules/mxc/", "target/generated-sources", "--add-opens", "java -jar"]:
            if unsafe in text and unsafe != "--add-opens":
                raise AssertionError("Consumer guide requires an implementation path or SDK entrypoint: " + unsafe)
    if {example.gate for example in examples} != {"project", "module", "support", "pure", "runtime", "backend", "pty"}:
        raise AssertionError("Documentation must retain all installation/runtime/behavior example families")
    return examples


def extract_commands(directory):
    commands = {}
    pattern = re.compile(r"<!-- mxc-command: ([\w-]+) -->\s*```bash\n(.*?)\n```", re.S)
    for document in sorted((ROOT / "docs/consumers").glob("*.md")):
        text = document.read_text(encoding="utf-8")
        matches = list(pattern.finditer(text))
        if len(matches) != len(re.findall(r"^```bash\s*$", text, re.M)):
            raise AssertionError("Shell recipe lacks extraction metadata: " + str(document))
        for match in matches:
            name, body = match.groups()
            if name in commands:
                raise AssertionError("Duplicate documentation command: " + name)
            path = directory / (name + ".sh")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("set -eu\n" + body + "\n", encoding="utf-8", newline="\n")
            commands[name] = path
    if set(commands) != {"classpath", "jpms", "native-maven", "native-jpms"}:
        raise AssertionError("Installation must retain each JVM and AOT command recipe")
    bash = "bash"
    if os.name == "nt" and (git := shutil.which("git")):
        bundled_bash = Path(git).parent.parent / "bin/bash.exe"
        if bundled_bash.is_file():
            bash = str(bundled_bash)
    for command in commands.values():
        run([bash, "-n", command.as_posix()])
    return commands


def compile_examples(examples, classpath, kotlin, directory):
    java = [example.source for example in examples if example.language == "java" and example.gate != "module"]
    module = next(example.source for example in examples if example.gate == "module")
    compile_java(java, classpath, directory / "classpath")
    compile_java([module, *java], classpath, directory / "jpms", modular=True)
    sources = [example.source for example in examples if example.language == "kotlin"]
    run([*kotlin, "-Werror", "-d", directory / "kotlin", *sources])
    return directory
