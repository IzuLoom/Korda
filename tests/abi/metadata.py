"""Independent C02/C05 oracle for the finite generated foreign-call inventory."""
from __future__ import annotations

import json


def descriptor(result, parameters, *, capture=False, variadic=None):
    value = {"returnType": result, "parameterTypes": parameters}
    options = {}
    if capture:
        options["captureCallState"] = True
    if variadic is not None:
        options["firstVariadicArg"] = variadic
    if options:
        value["options"] = options
    return value


# This test oracle is the reviewed C03/C05 POSIX table, independently of the
# generator's input file. Runtime dispatch belongs to the POSIX adapter owner.
POSIX = {
    "read": descriptor("long", ["int", "void*", "size_t"], capture=True),
    "write": descriptor("long", ["int", "void*", "size_t"], capture=True),
    "poll": descriptor("int", ["void*", "long", "int"], capture=True),
    "poll_darwin": descriptor("int", ["void*", "int", "int"], capture=True),
    "fcntl": descriptor("int", ["int", "int", "int"], capture=True, variadic=2),
    "sigemptyset": descriptor("int", ["void*"], capture=True),
    "sigaddset": descriptor("int", ["void*", "int"], capture=True),
    "sigpending": descriptor("int", ["void*"], capture=True),
    "sigismember": descriptor("int", ["void*", "int"], capture=True),
    "pthread_sigmask": descriptor("int", ["int", "void*", "void*"]),
    "sigtimedwait": descriptor("int", ["void*", "void*", "void*"], capture=True),
    "geteuid": descriptor("int", []),
}

WINDOWS_EXPORTS = {"mxc_probe_request_json", "mxc_probe_request_json_with_error"}
WINDOWS = {
    "GetFileAttributesW": descriptor("int", ["void*"]),
    "GetSystemDirectoryW": descriptor("int", ["void*", "int"]),
    "GetUserNameExW": descriptor("char", ["int", "void*", "void*"]),
    "LookupAccountSidW": descriptor("int", ["void*"] * 7),
    "PeekNamedPipe": descriptor("int", ["void*", "void*", "int", "void*", "void*", "void*"], capture=True),
    "ReadFile": descriptor("int", ["void*", "void*", "int", "void*", "void*"], capture=True),
    "SetHandleInformation": descriptor("int", ["void*", "int", "int"], capture=True),
    "SetNamedPipeHandleState": descriptor("int", ["void*"] * 4, capture=True),
    "WriteFile": descriptor("int", ["void*", "void*", "int", "void*", "void*"], capture=True),
}


def foreign_type(rust):
    # Keep this independent of the production generator's conversion function.
    if rust.startswith(("*const ", "*mut ")) or rust == "MxcTelemetryConsentPresenter":
        return "void*"
    try:
        return {"void": "void", "i32": "int", "u32": "int", "u16": "short",
                "usize": "size_t", "isize": "long long"}[rust]
    except KeyError as failure:
        raise ValueError("Unknown reviewed ABI metadata type: " + rust) from failure


def validate_metadata(inventory, abi):
    def exact(actual, expected):
        # JSON types matter: Python considers True equal to 1 and 2.0 equal
        # to 2, while those are not the registered Boolean/integer options.
        return json.dumps(actual, sort_keys=True, allow_nan=False) == json.dumps(expected, sort_keys=True)

    functions = {
        item["id"]: descriptor(foreign_type(item["return_rust_type"]),
            [foreign_type(parameter["rust_type"]) for parameter in item["parameters"]])
        for item in abi["entries"] if item["kind"] == "function"
        and (item["required_in_linux_runtime"] or item["id"] in WINDOWS_EXPORTS)
    }
    if len(functions) != 50 or not exact(inventory.get("functions"), functions):
        raise ValueError("Emitted MXC metadata differs from the 50 reviewed signatures or options")
    if not exact(inventory.get("posix"), POSIX):
        raise ValueError("Emitted POSIX metadata differs from the reviewed signatures/options")
    if not exact(inventory.get("windows"), WINDOWS):
        raise ValueError("Emitted Windows metadata differs from the reviewed signatures/options")
    callback = descriptor("int", ["void*", "void*"])
    if not exact(inventory.get("consentCallback"), callback):
        raise ValueError("Emitted callback metadata differs from the reviewed direct upcall")
    unique = {json.dumps(item, sort_keys=True): item for item in
              [*functions.values(), *POSIX.values(), *WINDOWS.values()]}
    expected = {"downcalls": [unique[key] for key in sorted(unique)]}
    if not exact(inventory.get("foreign"), expected):
        raise ValueError("Foreign registrations are not the exact option-preserving signature union")


def generated_options(source):
    # All 50 pinned MXC functions use ordinary, nonvariadic downcalls without
    # call-state capture or critical options. Check the actual generated calls.
    import re
    calls = re.findall(r"Linker\.nativeLinker\(\)\.downcallHandle\(([^;]+)\);", source)
    if len(calls) != 50 or any(re.sub(r"\s+", "", call) != "ADDR,DESC" for call in calls):
        raise ValueError("Generated MXC downcall options differ from the reviewed option-free set")
