#!/usr/bin/env python3
"""Bundle the PanVK graphics driver into the APK assets.

PanVK is FristOneRR's open-source Mesa Vulkan driver for Mali GPUs
(https://github.com/FristOneRR/FristOneRR-Panvk-Driver). The app reads
assets/graphics_driver/panvk-<version>.tar (or .tzst, which CI converts later)
and exposes "PanVK (Vulkan, Mali)" in the launcher driver list.

This script downloads the newest release package, unpacks it and writes a
normalised tar with:
    usr/lib/libvulkan_panfrost.so
    usr/share/vulkan/icd.d/panvk_icd.aarch64.json

The build must not fail when the download is not possible, so every problem is
reported as a warning and the script exits 0.
"""

import io
import json
import os
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile

REPO = "FristOneRR/FristOneRR-Panvk-Driver"
API_LATEST = "https://api.github.com/repos/%s/releases/latest" % REPO
PACKAGE_SUFFIXES = (".zip", ".tzst", ".tar.zst", ".tar.gz", ".tgz")
DRIVER_SO = "libvulkan_panfrost.so"

ICD_TEMPLATE = {
    "file_format_version": "1.0.0",
    "ICD": {
        "library_path": "usr/lib/%s" % DRIVER_SO,
        "api_version": "1.3.0",
    },
}


def warn(message):
    print("::warning::%s" % message)


def fetch(url):
    request = urllib.request.Request(
        url,
        headers={
            "User-Agent": "EraF3-CI",
            "Accept": "application/vnd.github+json",
        },
    )
    with urllib.request.urlopen(request, timeout=180) as response:
        return response.read()


def extract(blob, name, directory):
    lower = name.lower()
    if lower.endswith(".zip"):
        with zipfile.ZipFile(io.BytesIO(blob)) as archive:
            extract_all(archive, directory)
        return True
    if lower.endswith((".tar.gz", ".tgz")):
        with tarfile.open(fileobj=io.BytesIO(blob), mode="r:gz") as archive:
            extract_all(archive, directory)
        return True
    if lower.endswith((".tzst", ".tar.zst")):
        tar_bytes = subprocess.run(
            ["zstd", "-dc"], input=blob, check=True, capture_output=True
        ).stdout
        with tarfile.open(fileobj=io.BytesIO(tar_bytes), mode="r:") as archive:
            extract_all(archive, directory)
        return True
    return False


def extract_all(archive, directory):
    try:
        archive.extractall(directory, filter="data")
    except TypeError:
        # Python < 3.12 has no extraction filter argument.
        archive.extractall(directory)


def find_driver_files(root):
    driver_so = None
    icd_json = None
    for current, _dirs, files in os.walk(root):
        for name in files:
            path = os.path.join(current, name)
            if name.lower() == DRIVER_SO:
                driver_so = path
            elif name.lower().endswith(".json") and icd_json is None:
                try:
                    with open(path, encoding="utf-8", errors="ignore") as handle:
                        if '"library_path"' in handle.read():
                            icd_json = path
                except OSError:
                    pass
    return driver_so, icd_json


def main():
    asset_dir = sys.argv[1] if len(sys.argv) > 1 else (
        "graal_era_android/app/src/main/assets/graphics_driver"
    )
    os.makedirs(asset_dir, exist_ok=True)

    existing = sorted(
        name for name in os.listdir(asset_dir) if name.lower().startswith("panvk")
    )
    if existing:
        print("PanVK already bundled: %s" % ", ".join(existing))
        return 0

    try:
        release = json.loads(fetch(API_LATEST))
    except Exception as error:  # noqa: BLE001 - keep the build alive
        warn("Could not read the PanVK release list: %s" % error)
        return 0

    tag = release.get("tag_name") or "latest"
    version = tag[1:] if tag.startswith("v") else tag
    assets = release.get("assets") or []
    package = next(
        (
            asset
            for asset in assets
            if (asset.get("name") or "").lower().endswith(PACKAGE_SUFFIXES)
        ),
        None,
    )
    if package is None:
        warn("PanVK release %s has no driver package (.zip/.tzst)" % tag)
        return 0

    name = package["name"]
    print("Downloading PanVK %s (%s) ..." % (tag, name))
    try:
        blob = fetch(package["browser_download_url"])
    except Exception as error:  # noqa: BLE001
        warn("PanVK download failed: %s" % error)
        return 0

    work_dir = tempfile.mkdtemp(prefix="panvk-")
    try:
        if not extract(blob, name, work_dir):
            warn("Unsupported PanVK package format: %s" % name)
            return 0
    except Exception as error:  # noqa: BLE001
        warn("Could not unpack PanVK package %s: %s" % (name, error))
        return 0

    driver_so, icd_json = find_driver_files(work_dir)
    if driver_so is None:
        warn("No %s inside PanVK package %s" % (DRIVER_SO, name))
        return 0

    if icd_json is None:
        icd_json = os.path.join(work_dir, "panvk_icd.aarch64.json")
        with open(icd_json, "w", encoding="utf-8") as handle:
            json.dump(ICD_TEMPLATE, handle, indent=2)
        print("Wrote a Vulkan ICD json for %s" % DRIVER_SO)

    output = os.path.join(asset_dir, "panvk-%s.tar" % version)
    with tarfile.open(output, "w") as archive:
        archive.add(driver_so, arcname="usr/lib/%s" % DRIVER_SO)
        archive.add(
            icd_json,
            arcname="usr/share/vulkan/icd.d/%s" % os.path.basename(icd_json),
        )

    print(
        "Bundled PanVK %s -> %s (%d bytes)"
        % (version, output, os.path.getsize(output))
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
