"""Private, digest-pinned UBI9 Micro guest for opt-in real LXC measurements."""

from contextlib import contextmanager
import gzip
import hashlib
import json
import lzma
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
from unittest.mock import patch

RELEASE = "1796881810"
DISTRIBUTION = "ubi9-micro"
REGISTRY = "registry.access.redhat.com"
REPOSITORY = "ubi9/ubi-micro"
IDENTITY = f"{REGISTRY}/{REPOSITORY}:{RELEASE}"
SIGNER_FINGERPRINT = "567E347AD0044ADE55BA8A5F199E2F91FD431D51"
MANIFESTS = {
    "x86_64": ("amd64", "x86_64", "e5cdecd39026e037429dcea296bce24ae71bb2ab4e6737d711fa67cb7b891dcc"),
    "aarch64": ("arm64", "aarch64", "32de7f664ca70e9d7899ac4e63f39e71ba915c2ecc4f4c426a80a8739d47b120"),
}


def download(url, destination):
    subprocess.run(["curl", "--fail", "--silent", "--show-error", "--location", "--proto", "=https",
                    "--proto-redir", "=https", "--retry", "2", "--max-time", "90", "--output", destination, url],
                   check=True)
    return destination.read_bytes()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def verified_blob(data, descriptor):
    if len(data) != descriptor["size"] or "sha256:" + digest(data) != descriptor["digest"]:
        raise ValueError("The OCI blob differs from the signed manifest")
    return data


def signed_rootfs(work, host):
    if host not in MANIFESTS:
        raise ValueError(f"No pinned UBI9 Micro manifest for host {host}")
    arch, personality, sha = MANIFESTS[host]
    registry = f"https://{REGISTRY}/v2/{REPOSITORY}"
    manifest = download(f"{registry}/manifests/sha256:{sha}", work / "manifest")
    if digest(manifest) != sha:
        raise ValueError("The UBI9 manifest differs from the pinned host manifest")
    download("https://www.redhat.com/security/data/fd431d51.txt", work / "key.asc")
    gpg = ["gpg", "--batch", "--homedir", str(work)]
    fingerprint = subprocess.check_output([*gpg, "--with-colons", "--show-keys", work / "key.asc"], text=True)
    fingerprints = [line.split(":")[9] for line in fingerprint.splitlines() if line.startswith("fpr:")]
    if fingerprints != [SIGNER_FINGERPRINT]:
        raise ValueError("Unexpected Red Hat release key")
    subprocess.run([*gpg, "--dearmor", "--output", work / "keyring", work / "key.asc"], check=True)
    download(f"https://access.redhat.com/webassets/docker/content/sigstore/{REPOSITORY}@sha256={sha}/signature-1",
             work / "signature")
    signature = json.loads(subprocess.check_output(["gpgv", "--homedir", work, "--keyring", work / "keyring",
                                                    "--output", "-", work / "signature"]))
    if signature["critical"] != {"type": "atomic container signature", "identity": {"docker-reference": IDENTITY},
                                 "image": {"docker-manifest-digest": "sha256:" + sha}}:
        raise ValueError("The OCI signature does not bind the pinned repository, version and manifest")
    image = json.loads(manifest)
    if image["schemaVersion"] != 2 or len(image["layers"]) != 1:
        raise ValueError("Expected the pinned single-layer UBI9 Micro image")

    def blob(descriptor, filename):
        return verified_blob(download(f"{registry}/blobs/{descriptor['digest']}", work / filename), descriptor)

    config = json.loads(blob(image["config"], "config.json"))
    layer = image["layers"][0]
    if (config["os"] != "linux" or config["architecture"] != arch or
            layer["mediaType"] != "application/vnd.docker.image.rootfs.diff.tar.gzip"):
        raise ValueError("UBI9 architecture, OS or rootfs compression differs")
    tar = gzip.decompress(blob(layer, "layer.gz"))
    raw_sha = digest(tar)
    if config["rootfs"] != {"type": "layers", "diff_ids": ["sha256:" + raw_sha]}:
        raise ValueError("The unpacked OCI tar differs from the signed configuration")
    return tar, {"ociReference": IDENTITY, "architecture": arch, "lxcArchitecture": personality,
                 "signingKey": SIGNER_FINGERPRINT, "manifestSha256": sha, "configSha256": image["config"]["digest"][7:],
                 "originalLayerSha256": layer["digest"][7:], "uncompressedTarSha256": raw_sha,
                 "uncompressedTarBytes": len(tar)}


def cache_hashes(directory):
    hashes = {}
    for path in directory.iterdir():
        if path.is_symlink() or not path.is_file():
            raise ValueError("Unexpected entry in private LXC image cache: " + str(path))
        with path.open("rb") as data:
            hashes[path.name] = hashlib.file_digest(data, "sha256").hexdigest()
    return hashes


@contextmanager
def private_guest(parent):
    """Use only the performance fixture's owner-only or mapped-uid-traversable parent."""
    with tempfile.TemporaryDirectory(prefix="ubi9-download-") as downloaded:
        tar, receipt = signed_rootfs(Path(downloaded), platform.machine())
    base = parent / "ubi9-performance-guest"
    base.mkdir(mode=0o755)
    cache = base / "cache"
    directory = cache / "download" / DISTRIBUTION / RELEASE / receipt["architecture"] / "default"
    directory.mkdir(parents=True)
    # Input permissions must allow root in the configured user namespace to read
    # public image bytes, including when the caller uses a restrictive umask.
    for path in [base, cache, cache / "download", *directory.parents[:3], directory]:
        path.chmod(0o755)
    archive = lzma.compress(tar, format=lzma.FORMAT_XZ, preset=3)
    if lzma.decompress(archive) != tar:
        raise ValueError("The LXC download cache does not reproduce the signed OCI tar")
    common = "lxc.include = LXC_TEMPLATE_CONFIG/common.conf\n"
    options = f"lxc.arch = {receipt['lxcArchitecture']}\nlxc.init.cmd = /usr/bin/sleep infinity\n"
    files = {"rootfs.tar.xz": archive, "config": (common + options).encode(),
             "config-user": (common + "lxc.include = LXC_TEMPLATE_CONFIG/userns.conf\n" + options).encode(),
             "build_id": (receipt["manifestSha256"] + "\n").encode()}
    for name, data in files.items():
        path = directory / name
        path.write_bytes(data)
        path.chmod(0o444)
    receipt.update(lxcDistribution=DISTRIBUTION, lxcRelease=RELEASE, archiveBytes=len(archive),
                   archiveSha256=digest(archive), templateConfigSha256=digest(files["config"]),
                   templateUserConfigSha256=digest(files["config-user"]))
    hashes = {name: digest(data) for name, data in files.items()}
    if cache_hashes(directory) != hashes:
        raise ValueError("The staged LXC cache differs from the verified OCI inputs")
    del archive, tar, files
    # Keep a failed live container outside the auto-cleaned workload tree. A
    # fixed fixture gets the same exclusive storage name on every clean run.
    store = parent.with_name(parent.name + "-ubi9-containers")
    store.mkdir(mode=0o700)
    shutil.copystat(parent, store)  # Includes the Linux ACL for the mapped root UID.
    with patch.dict(os.environ, {"LXC_CACHE_PATH": str(cache), "LXC_PATH": str(store),
                                 "MXC_TEST_LXC_DISTRIBUTION": DISTRIBUTION, "MXC_TEST_LXC_RELEASE": RELEASE}):
        try:
            yield receipt
        finally:
            try:
                store.rmdir()
            except OSError as error:
                raise RuntimeError(f"Could not remove the private LXC store {store}; retained for inspection") from error
            if cache_hashes(directory) != hashes:
                raise RuntimeError("The LXC guest archive or template metadata changed during measurement")
