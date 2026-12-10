"""Load a canonical eng/ci command without maintaining a second implementation."""

import importlib.util
from pathlib import Path
import runpy
import sys
import unittest


def load(name, caller):
    directory = Path(caller).resolve().parents[2] / "eng/ci"
    sys.path.insert(0, str(directory))
    is_test = Path(caller).name.startswith("test_")
    target = directory / ("tests" if is_test else "") / Path(caller).name
    if name == "__main__" and not is_test:
        runpy.run_path(str(target), run_name="__main__")
        return
    # Discovery checks the wrapper's __file__. Keep that module identity while
    # loading the actual tests with canonical globals and canonical file paths.
    canonical_name = "_korda_canonical_" + Path(caller).stem if is_test else name
    spec = importlib.util.spec_from_file_location(canonical_name, target)
    module = importlib.util.module_from_spec(spec)
    sys.modules[canonical_name] = module
    spec.loader.exec_module(module)
    if is_test:
        if name == "__main__":
            unittest.main(module=module)
        else:
            sys.modules[name].load_tests = lambda loader, tests, pattern: loader.loadTestsFromModule(module)
