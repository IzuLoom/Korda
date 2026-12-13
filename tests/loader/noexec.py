#!/usr/bin/env python3
"""Exercise noexec only in a newly created private user/mount namespace."""

import argparse
import ctypes
import errno
import hashlib
import os
from pathlib import Path
import subprocess
import sys


class MountUnavailable(OSError):
    """The kernel rejected the setup operation before the loader was executed."""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--parent-namespace", required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--native-sha256", required=True)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if os.readlink("/proc/self/ns/mnt") == args.parent_namespace:
        raise RuntimeError("Refusing a test mount in the caller's namespace")
    cache = args.cache.resolve(strict=True)
    if not cache.is_dir() or any(cache.iterdir()):
        raise RuntimeError("The noexec mount point must be a new empty disposable directory")
    libc = ctypes.CDLL(None, use_errno=True)
    libc.mount.argtypes = (ctypes.c_char_p, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_ulong, ctypes.c_void_p)
    libc.mount.restype = ctypes.c_int
    if libc.mount(None, b"/", None, (1 << 14) | (1 << 18), None):
        raise MountUnavailable(ctypes.get_errno(), "Cannot make the child mount namespace private")
    # The host filesystem is unchanged; this mount disappears with the child.
    if libc.mount(b"tmpfs", os.fsencode(cache), b"tmpfs", 2 | 4 | 8, b"mode=0700,size=32m"):
        raise MountUnavailable(ctypes.get_errno(), "Cannot create the private noexec fixture")
    if not os.statvfs(cache).f_flag & os.ST_NOEXEC:
        raise AssertionError("The private fixture is not actually mounted noexec")
    print("NOEXEC_MOUNT_READY", flush=True)
    command = args.command[1:] if args.command and args.command[0] == "--" else args.command
    if not command:
        raise ValueError("The actual packaged loader probe command is required")
    result = subprocess.run(command, env=dict(os.environ, XDG_CACHE_HOME=str(cache)))
    if result.returncode:
        return result.returncode
    libraries = list(cache.rglob("libmxc_ffi.so"))
    if len(libraries) != 1 or hashlib.sha256(libraries[0].read_bytes()).hexdigest() != args.native_sha256:
        raise AssertionError("The noexec negative must extract the real verified library before refusing its mapping")
    print("Private noexec mapping refusal and sticky loader failure verified")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except MountUnavailable as error:
        if error.errno in {errno.EPERM, errno.EACCES}:
            category = "permission"
        elif error.errno in {errno.ENOSYS, errno.EOPNOTSUPP}:
            category = "unsupported"
        else:
            raise
        print(f"BLOCKED noexec mount {category}: {error}", file=sys.stderr)
        raise SystemExit(77)
