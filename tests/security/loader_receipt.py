"""Execute the loader owner's assertions on the same installed candidate in an isolated process."""
import argparse
import importlib.util
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--native-image", action="store_true")
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location("korda_loader_control", ROOT / "tests/loader/check.py")
    loader = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loader)
    loader.DIRECTORY = args.directory
    jar, classpath = loader.sdk()
    # The security driver owns the private parent and removes it after its AOT
    # probes have consumed the exact fixture JARs that the owner tested here.
    workspace = args.directory / "workspace"
    workspace.mkdir(parents=True, mode=0o700)
    loader.run_suite(jar, classpath, workspace, aot=args.native_image)


if __name__ == "__main__":
    try:
        main()
    except FileNotFoundError as error:
        print("BLOCKED loader prerequisite:", error, file=sys.stderr)
        raise SystemExit(2)
