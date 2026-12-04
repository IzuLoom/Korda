"""Load a canonical eng/ci command without maintaining a second implementation."""

import importlib.util
from pathlib import Path
import sys


def load(name, caller):
    directory = Path(caller).resolve().parents[2] / "eng/ci"
    sys.path.insert(0, str(directory))
    target = directory / ("tests" if Path(caller).name.startswith("test_") else "") / Path(caller).name
    spec = importlib.util.spec_from_file_location(name, target)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
