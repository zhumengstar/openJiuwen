#!/usr/bin/env python3
"""Describe local Docker-save archives for CCE packaging, without registry digests.

The generated OCI manifests describe the exact stored config and layer bytes.
Their digests identify this local representation, not a registry manifest.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import logging
import sys
import tarfile
import tempfile
from pathlib import Path, PurePosixPath
from typing import Any

from package_release import ARCHES, ArchiveBudget, inspect_archive, safe_archive_path, validate_image_ref

COMPONENTS = {
    "runtime": ["backend", "jiuwenbox"],
    "frontend": ["frontend"],
    "auth": ["auth-server"],
    "maintenance": ["opsctl-runtime"],
}
IMAGE_IDS = ("backend", "frontend", "auth-server", "jiuwenbox", "opsctl-runtime")
OCI = "application/vnd.oci.image."


def digest(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


def encode(value: Any) -> bytes:
    return (json.dumps(value, sort_keys=True, separators=(",", ":")) + "\n").encode("utf-8")


def safe_member_name(name: Any) -> str:
    if not isinstance(name, str) or not name:
        raise ValueError("unsafe image archive entry or reference")
    if "\\" in name or PurePosixPath(name).is_absolute() or ".." in name.split("/"):
        raise ValueError("unsafe image archive entry or reference")
    return str(PurePosixPath(name))


def describe_archive(archive: Path, image_id: str, reference: str, arch: str) -> tuple[dict, bytes]:
    budget = ArchiveBudget(archive)
    with tarfile.open(archive, "r:") as tar:
        members = {}
        for member in budget.members(tar):
            name = safe_member_name(member.name)
            if name in members or not (member.isfile() or member.isdir()):
                raise ValueError("image archive contains duplicate, linked or special entries")
            members[name] = member

        def member_file(name: Any):
            member = members.get(safe_member_name(name))
            if member is None or not member.isfile():
                raise ValueError("image archive reference is missing or is not a file")
            return member

        def read_json_bytes(name: str) -> bytes:
            metadata_entry = member_file(name)
            with tar.extractfile(metadata_entry) as metadata_stream:
                return budget.read_metadata(metadata_stream, metadata_entry.size)

        saved = json.loads(read_json_bytes("manifest.json"))
        if not isinstance(saved, list) or len(saved) != 1 or not isinstance(saved[0], dict):
            raise ValueError("image archive must contain exactly the declared tagged image")
        tags = saved[0].get("RepoTags")
        if not isinstance(tags, list) or reference not in tags:
            raise ValueError("image archive must contain exactly the declared tagged image")
        config_bytes = read_json_bytes(saved[0].get("Config"))
        config = json.loads(config_bytes)
        if not isinstance(config, dict) or f"{config.get('os')}/{config.get('architecture')}" != ARCHES[arch]:
            raise ValueError("archive config platform does not match requested architecture")
        layers = saved[0].get("Layers")
        if not isinstance(layers, list):
            raise ValueError("image archive Layers must be a list")
        descriptors = []
        for layer in layers:
            member = member_file(layer)
            hasher = hashlib.sha256()
            with tar.extractfile(member) as stream:
                prefix = stream.read(4)
                if prefix == b"\x28\xb5\x2f\xfd":
                    raise ValueError("zstd archive layers are not supported by the package verifier")
                layer_bytes = budget.consume(len(prefix), 0)
                hasher.update(prefix)
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    layer_bytes = budget.consume(len(chunk), layer_bytes)
                    hasher.update(chunk)
            descriptors.append({"mediaType": OCI + "layer.v1.tar" + ("+gzip" if prefix[:2] == b"\x1f\x8b" else ""),
                                "digest": "sha256:" + hasher.hexdigest(), "size": member.size})
    manifest_bytes = encode({
        "schemaVersion": 2,
        "mediaType": OCI + "manifest.v1+json",
        "config": {"mediaType": OCI + "config.v1+json", "digest": digest(config_bytes), "size": len(config_bytes)},
        "layers": descriptors,
        "annotations": {"org.opencontainers.image.description":
                        "Local Docker-save archive representation; not a registry-retrieved manifest."},
    })
    item = {"id": image_id, "archive": f"images/{image_id}.tar", "archiveRef": reference,
            "sourceManifestFile": f"manifests/{image_id}.json", "sourceManifestDigest": digest(manifest_bytes),
            "configDigest": digest(config_bytes), "platform": ARCHES[arch],
            "purpose": "maintenance" if image_id == "opsctl-runtime" else "business"}
    return item, manifest_bytes


def prepare(input_root: Path, arch: str, image_specs: list[str]) -> Path:
    if arch not in ARCHES:
        raise ValueError("unsupported architecture")
    references = {}
    for spec in image_specs:
        image_id, separator, reference = spec.partition("=")
        if not separator or image_id not in IMAGE_IDS or image_id in references:
            raise ValueError("--image requires a unique standard image ID followed by =archiveRef")
        references[image_id] = validate_image_ref(reference, f"image {image_id}.archiveRef")
    if set(references) != set(IMAGE_IDS):
        raise ValueError("--image must declare all five standard image IDs")
    if input_root.is_symlink() or not input_root.is_dir():
        raise ValueError("input-root must be an existing directory, not a symbolic link")
    input_root = input_root.resolve()
    manifest_dir = input_root / "manifests"
    metadata_path = input_root / "images.json"
    if manifest_dir.is_symlink() or (manifest_dir.exists() and not manifest_dir.is_dir()):
        raise ValueError("unsafe manifests output directory")
    outputs = [metadata_path, *(manifest_dir / f"{image_id}.json" for image_id in IMAGE_IDS)]
    if any(path.exists() or path.is_symlink() for path in outputs):
        raise ValueError("image metadata output already exists")
    images = []
    # Validate every image before publishing any metadata into the input directory.
    with tempfile.TemporaryDirectory(prefix=".image-metadata-", dir=input_root) as temporary:
        staging = Path(temporary)
        (staging / "manifests").mkdir()
        for image_id in IMAGE_IDS:
            archive = safe_archive_path(f"images/{image_id}.tar", input_root)
            item, manifest_bytes = describe_archive(archive, image_id, references[image_id], arch)
            (staging / item["sourceManifestFile"]).write_bytes(manifest_bytes)
            inspect_archive(archive, item, staging)
            images.append(item)
        manifest_dir.mkdir(exist_ok=True)
        for item in images:
            (staging / item["sourceManifestFile"]).rename(input_root / item["sourceManifestFile"])
        metadata_path.write_bytes(encode({"components": COMPONENTS, "images": images}))
    return metadata_path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input-root", type=Path, required=True)
    parser.add_argument("--arch", choices=sorted(ARCHES), required=True)
    parser.add_argument("--image", action="append", required=True, metavar="ID=ARCHIVE_REF")
    args = parser.parse_args()
    sys.stdout.write(f"{prepare(args.input_root, args.arch, args.image)}\n")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError, tarfile.TarError, KeyError, TypeError) as exc:
        logging.basicConfig(format="%(message)s")
        logging.error("error: %s", exc)
        raise SystemExit(1) from exc
