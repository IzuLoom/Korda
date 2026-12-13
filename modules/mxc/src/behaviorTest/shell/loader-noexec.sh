#!/bin/sh
# This fixture must run entirely within the disposable namespace created by unshare.
set -eu
parent_namespace="$1"
expected_digest="$2"
shift 2
actual_namespace=$(readlink /proc/self/ns/mnt)
if [ "$actual_namespace" = "$parent_namespace" ] || [ -z "$actual_namespace" ]; then
    echo "Refusing to mount in the parent namespace" >&2
    exit 1
fi
if [ ! -d /mnt ] || [ -n "$(find /mnt -mindepth 1 -maxdepth 1 -print -quit)" ]; then
    echo "Fixture requires an empty temporary mount point at /mnt" >&2
    exit 1
fi
if ! mount_output=$(mount -t tmpfs -o noexec,nosuid,nodev,mode=0700,size=32m none /mnt 2>&1); then
    case "$mount_output" in
        *"Operation not permitted"*|*"permission denied"*|*"Permission denied"*)
            printf 'BLOCKED noexec mount permission: %s\n' "$mount_output" >&2
            exit 77 ;;
        *) printf '%s\n' "$mount_output" >&2; exit 1 ;;
    esac
fi
findmnt -no OPTIONS -T /mnt | grep -Eq '(^|,)noexec(,|$)'
echo 'NOEXEC_MOUNT_READY'
XDG_CACHE_HOME=/mnt "$@"
count=$(find /mnt -name libmxc_ffi.so -type f | wc -l)
[ "$count" -eq 1 ]
digest=$(find /mnt -name libmxc_ffi.so -type f -exec sha256sum '{}' \; | cut -d' ' -f1)
[ "$digest" = "$expected_digest" ]
echo 'NOEXEC_MAPPING_PASSED'
