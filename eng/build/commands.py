"""Locate the platform-specific launchers for the pinned build tools."""

import os
from pathlib import Path
import shlex
import shutil


def maven_wrapper(root):
    return root / ("mvnw.cmd" if os.name == "nt" else "mvnw")


def maven_options(environment=None):
    environment = os.environ if environment is None else environment
    value = environment.get("MXC_MAVEN_ARGS", "")
    if os.name != "nt":
        return shlex.split(value)
    # Preserve native paths with backslashes while accepting both quote styles
    # and the adjacent quoted segments produced by shlex.join.
    lexer = shlex.shlex(value, posix=True)
    lexer.whitespace_split = True
    lexer.commenters = ""
    lexer.escape = ""
    return list(lexer)


def java_tool(name):
    home = os.environ.get("JAVA_HOME")
    if home:
        binary = Path(home) / "bin"
        names = (name + ".exe", name + ".cmd", name + ".bat") if os.name == "nt" else (name,)
        for candidate in names:
            if (binary / candidate).is_file():
                return str(binary / candidate)
    else:
        candidate = shutil.which(name)
        if candidate:
            return candidate
    raise FileNotFoundError("Required Java 25 tool is unavailable: " + name)


def native_executable(name):
    return name.with_name(name.name + ".exe") if os.name == "nt" else name
