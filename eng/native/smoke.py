"""Run common MXC C ABI smoke calls against a matching native library."""
import ctypes
import json
from pathlib import Path
import sys

from source import PINS


class ErrorDetail(ctypes.Structure):
    _fields_ = [(name, ctypes.c_void_p) for name in
                ("message_utf8", "operation_utf8", "native_code_utf8", "remediation_utf8")]


def smoke(library: Path, openssl: bool = True) -> dict:
    """Run real version, discovery and malformed-request cleanup, without a backend."""
    native = ctypes.CDLL(str(library.resolve()))
    native.mxc_version.argtypes = []
    native.mxc_version.restype = ctypes.c_char_p
    version = native.mxc_version().decode("utf-8", "strict")
    if version != PINS["nativeVersion"]:
        raise RuntimeError("Unexpected native mxc_version(): " + version)
    runtime = {}
    if openssl:
        openssl_version = native.OpenSSL_version
        openssl_version.argtypes = [ctypes.c_int]
        openssl_version.restype = ctypes.c_char_p
        openssl_number = native.OpenSSL_version_num
        openssl_number.argtypes = []
        openssl_number.restype = ctypes.c_ulong
        runtime["opensslRuntime"] = {
            "versionText": openssl_version(0).decode("utf-8", "strict"),
            "versionNumber": format(openssl_number(), "x"),
            "source": "OpenSSL symbols resolved from the loaded MXC library dependency scope",
        }
    native.mxc_string_free.argtypes = [ctypes.c_void_p]
    native.mxc_string_free.restype = None
    observations = {}
    for symbol in ("mxc_available_backends_json", "mxc_platform_support_json"):
        function = getattr(native, symbol)
        function.argtypes = []
        function.restype = ctypes.c_void_p
        pointer = function()
        if not pointer:
            raise RuntimeError(symbol + " returned a null owned result")
        try:
            observations[symbol] = json.loads(ctypes.string_at(pointer).decode("utf-8", "strict"))
        finally:
            native.mxc_string_free(pointer)
    native.mxc_spawn_json.argtypes = [ctypes.c_char_p, ctypes.c_int32,
                                     ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(ErrorDetail)]
    native.mxc_spawn_json.restype = ctypes.c_int32
    native.mxc_error_detail_free.argtypes = [ctypes.POINTER(ErrorDetail)]
    native.mxc_error_detail_free.restype = None
    native.mxc_sandbox_free.argtypes = [ctypes.c_void_p]
    native.mxc_sandbox_free.restype = None
    for _ in range(64):
        handle = ctypes.c_void_p()
        error = ErrorDetail()
        try:
            status = native.mxc_spawn_json(b"{}", 0, ctypes.byref(handle), ctypes.byref(error))
            if status != 1 or handle.value or not error.message_utf8:
                raise RuntimeError("Real malformed spawn did not preserve status/null-handle/error")
            ctypes.string_at(error.message_utf8).decode("utf-8", "strict")
        finally:
            if handle.value:
                native.mxc_sandbox_free(handle)
            native.mxc_error_detail_free(ctypes.byref(error))
        if any(getattr(error, name) for name, _ in error._fields_):
            raise RuntimeError("Error destruction did not clear every owned string")
    return {"version": version, **runtime,
            "malformedSpawnIterations": 64, "discovery": observations}


if __name__ == "__main__":
    print(json.dumps(smoke(Path(sys.argv[1]), openssl=False)))
