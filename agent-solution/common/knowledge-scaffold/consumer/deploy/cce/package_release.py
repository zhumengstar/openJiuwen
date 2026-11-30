#!/usr/bin/env python3
"""Build a CCE release directory from pre-built image archives and metadata."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import logging
import re
import shutil
import sys
import tarfile
import time
from pathlib import Path
from typing import Any

import yaml

DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
ARCHES = {"amd64": "linux/amd64", "arm64": "linux/arm64"}
RELEASE_PLATFORMS = {"amd64": "linux-amd64", "arm64": "linux-arm64"}
PURPOSES = {"business", "maintenance"}
TOP_KEYS = {"releaseVersion", "chartVersion", "platform", "components", "images"}
MAX_ARCHIVE_MEMBERS = 100_000
MAX_METADATA_BYTES = 16 * 1024 * 1024
MAX_ARCHIVE_BYTES = 64 * 1024**3
MAX_LAYER_BYTES = 32 * 1024**3
MAX_EXPANDED_BYTES = 128 * 1024**3
MAX_ARCHIVE_SECONDS = 3600


def fail(message: str) -> None:
    raise ValueError(message)


class ArchiveBudget:
    def __init__(self, archive: Path) -> None:
        if archive.stat().st_size > MAX_ARCHIVE_BYTES:
            fail("image archive exceeds size limit")
        self.deadline = time.monotonic() + MAX_ARCHIVE_SECONDS
        self.expanded_bytes = 0

    def check_time(self) -> None:
        if time.monotonic() >= self.deadline:
            fail("image archive processing time limit exceeded")

    def members(self, archive: tarfile.TarFile):
        total_size = 0
        for count, member in enumerate(archive, 1):
            self.check_time()
            if count > MAX_ARCHIVE_MEMBERS:
                fail("image archive entry count limit exceeded")
            total_size += member.size
            if member.size < 0 or total_size > MAX_ARCHIVE_BYTES:
                fail("image archive entry size limit exceeded")
            yield member

    def read_metadata(self, stream: Any, size: int) -> bytes:
        self.check_time()
        if size < 0 or size > MAX_METADATA_BYTES:
            fail("image metadata size limit exceeded")
        data = stream.read(MAX_METADATA_BYTES + 1)
        if len(data) > MAX_METADATA_BYTES:
            fail("image metadata size limit exceeded")
        if len(data) != size:
            fail("image metadata size mismatch")
        self.check_time()
        return data

    def consume(self, size: int, layer_bytes: int) -> int:
        self.check_time()
        self.expanded_bytes += size
        layer_bytes += size
        if layer_bytes > MAX_LAYER_BYTES or self.expanded_bytes > MAX_EXPANDED_BYTES:
            fail("image archive expanded size limit exceeded")
        return layer_bytes


def load_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"cannot read JSON metadata {path}: {exc}")
    if not isinstance(value, dict):
        fail(f"metadata root must be an object: {path}")
    return value


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_image_ref(value: Any, field: str) -> str:
    if not isinstance(value, str):
        fail(f"{field} must contain an explicit unique non-latest tag")
    tagged_reference = re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/-]*:[A-Za-z0-9_][A-Za-z0-9_.-]*", value)
    if not tagged_reference or value.rsplit(":", 1)[-1].lower() == "latest" or "@" in value:
        fail(f"{field} must contain an explicit unique non-latest tag")
    return value


def validate_digest(value: Any, field: str) -> str:
    if not isinstance(value, str) or not DIGEST_RE.fullmatch(value):
        fail(f"{field} must be a lowercase sha256 digest")
    return value


def safe_archive_path(value: Any, source_root: Path) -> Path:
    if not isinstance(value, str) or not value or Path(value).is_absolute():
        fail("image archive must be a relative path")
    raw = source_root / value
    if any(part.is_symlink() for part in [raw, *raw.parents] if part != source_root.parent):
        fail("image archive path contains a symbolic link")
    candidate = raw.resolve()
    try:
        candidate.relative_to(source_root.resolve())
    except ValueError:
        fail(f"image archive escapes the input directory: {value}")
    if not candidate.is_file():
        fail(f"image archive does not exist: {candidate}")
    if candidate.suffix != ".tar":
        fail(f"image archive must be an uncompressed .tar file: {candidate}")
    return candidate


class _DigestReader:
    def __init__(self, stream: Any, digest: Any, prefix: bytes) -> None:
        self.stream = stream
        self.digest = digest
        self.prefix = prefix
        self.used_prefix = False

    def read(self, size: int = -1) -> bytes:
        if not self.used_prefix:
            self.used_prefix = True
            remaining = -1 if size < 0 else max(0, size - len(self.prefix))
            data = self.stream.read(remaining)
            self.digest.update(data)
            return self.prefix + data
        data = self.stream.read(size)
        self.digest.update(data)
        return data


def inspect_archive(archive: Path, item: dict[str, Any], source_root: Path) -> None:
    """Check Docker-save config identity against the supplied source manifest."""
    budget = ArchiveBudget(archive)
    manifest_path = safe_input_path(item.get("sourceManifestFile"), source_root)
    with manifest_path.open("rb") as manifest_stream:
        manifest_bytes = budget.read_metadata(manifest_stream, manifest_path.stat().st_size)
    if "sha256:" + hashlib.sha256(manifest_bytes).hexdigest() != item["sourceManifestDigest"]:
        fail("source manifest bytes do not match sourceManifestDigest")
    manifest = json.loads(manifest_bytes)
    if manifest.get("schemaVersion") != 2 or manifest.get("config", {}).get("digest") != item["configDigest"]:
        fail("source manifest must be a single-platform v2 manifest referring to configDigest")
    with tarfile.open(archive, "r:") as tar:
        members = list(budget.members(tar))
        names = [m.name for m in members]
        unsafe_members = any(
            member.issym() or member.islnk() or not (member.isfile() or member.isdir())
            for member in members
        )
        if len(names) != len(set(names)) or unsafe_members:
            fail("image archive contains duplicate, linked or special entries")
        for name in names:
            if Path(name).is_absolute() or ".." in Path(name).parts:
                fail("unsafe image archive entry")

        def read(metadata_name: str) -> bytes:
            metadata_entry = tar.getmember(metadata_name)
            if not metadata_entry.isfile():
                fail("image archive metadata entry is not a file")
            with tar.extractfile(metadata_entry) as metadata_stream:
                return budget.read_metadata(metadata_stream, metadata_entry.size)

        saved = json.loads(read("manifest.json"))
        if len(saved) != 1 or item["archiveRef"] not in saved[0].get("RepoTags", []):
            fail("image archive must contain exactly the declared tagged image")
        config_bytes = read(saved[0]["Config"])
        if "sha256:" + hashlib.sha256(config_bytes).hexdigest() != item["configDigest"]:
            fail("archive config bytes do not match configDigest")
        config = json.loads(config_bytes)
        if f"{config.get('os')}/{config.get('architecture')}" != item["platform"]:
            fail("archive config platform does not match metadata")
        layers = saved[0].get("Layers", [])
        diff_ids = config.get("rootfs", {}).get("diff_ids", [])
        if len(layers) != len(diff_ids) or len(layers) != len(manifest.get("layers", [])):
            fail("archive, config and source manifest layer counts differ")
        source_layers = manifest.get("layers", [])
        for layer, expected, source_layer in zip(layers, diff_ids, source_layers):
            member = tar.getmember(layer)
            if not member.isfile():
                fail("missing archive layer")
            compressed_digest = hashlib.sha256()
            uncompressed_digest = hashlib.sha256()
            layer_bytes = 0
            with tar.extractfile(member) as stream:
                prefix = stream.read(2)
                if len(prefix) != 2:
                    fail("archive layer is empty or truncated")
                compressed_digest.update(prefix)
                if prefix == b"\x1f\x8b":
                    with gzip.GzipFile(fileobj=_DigestReader(stream, compressed_digest, prefix)) as decompressor:
                        for chunk in iter(lambda: decompressor.read(1024 * 1024), b""):
                            layer_bytes = budget.consume(len(chunk), layer_bytes)
                            uncompressed_digest.update(chunk)
                else:
                    layer_bytes = budget.consume(len(prefix), layer_bytes)
                    uncompressed_digest.update(prefix)
                    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                        layer_bytes = budget.consume(len(chunk), layer_bytes)
                        compressed_digest.update(chunk)
                        uncompressed_digest.update(chunk)
            budget.check_time()
            if "sha256:" + compressed_digest.hexdigest() != source_layer.get("digest"):
                fail("archive layer does not match source manifest digest")
            if "sha256:" + uncompressed_digest.hexdigest() != expected:
                fail("archive layer does not match config diff_id")


def safe_input_path(value: Any, root: Path) -> Path:
    if not isinstance(value, str) or not value or Path(value).is_absolute():
        fail("sourceManifestFile must be relative to input-root")
    raw = root / value
    if raw.is_symlink():
        fail("sourceManifestFile cannot be a symbolic link")
    path = raw.resolve()
    if not path.is_relative_to(root.resolve()) or not path.is_file():
        fail("sourceManifestFile missing or outside input-root")
    return path


def copy_tree(source: Path, destination: Path) -> None:
    if not source.is_dir() or source.is_symlink():
        fail(f"required directory is missing or unsafe: {source}")
    for path in source.rglob("*"):
        if path.is_symlink():
            fail(f"delivery source contains a symlink: {path}")
    shutil.copytree(source, destination, dirs_exist_ok=True,
                    ignore=shutil.ignore_patterns("__pycache__", "*.pyc"))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--arch", choices=sorted(ARCHES), required=True)
    parser.add_argument("--images-manifest", type=Path, required=True,
                        help="JSON metadata for already-built and verified image archives")
    parser.add_argument("--input-root", type=Path, required=True,
                        help="root against which image archive paths in metadata are resolved")
    parser.add_argument("--cce-root", type=Path, required=True,
                        help="consumer/deploy/cce directory containing the chart and templates")
    parser.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()

    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:\.[0-9]+)?(?:-[A-Za-z0-9.-]+)?(?:\+[A-Za-z0-9.-]+)?", args.version):
        fail("release version must have three or four numeric components with optional version suffixes")
    cce_root = args.cce_root.resolve()
    chart = yaml.safe_load((cce_root / "chart" / "Chart.yaml").read_text())
    chart_version = chart.get("version") if isinstance(chart, dict) else None
    numeric = r"(?:0|[1-9][0-9]*)"
    prerelease = rf"(?:{numeric}|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
    semver = (rf"{numeric}\.{numeric}\.{numeric}(?:-{prerelease}(?:\.{prerelease})*)?"
              r"(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?")
    if not isinstance(chart_version, str) or not re.fullmatch(semver, chart_version):
        fail("Chart.yaml version must be a semantic version")
    input_root = args.input_root.resolve()
    metadata = load_json(args.images_manifest.resolve())
    if set(metadata) - TOP_KEYS:
        fail(f"unknown image metadata fields: {sorted(set(metadata) - TOP_KEYS)}")
    images = metadata.get("images")
    components = metadata.get("components")
    if not isinstance(images, list) or not images:
        fail("images metadata must contain a non-empty list")
    if not isinstance(components, dict) or not components:
        fail("images metadata must contain non-empty components")
    expected_platform = ARCHES[args.arch]
    for name, expected in (
        ("releaseVersion", args.version),
        ("chartVersion", chart_version),
        ("platform", RELEASE_PLATFORMS[args.arch]),
    ):
        if name in metadata and metadata[name] != expected:
            fail(f"metadata {name} differs from requested package")
    image_items: dict[str, dict[str, Any]] = {}
    image_ids: set[str] = set()
    copied_archives: list[tuple[Path, Path]] = []
    for item in images:
        if not isinstance(item, dict):
            fail("each image metadata item must be an object")
        required = {
            "id", "archive", "archiveRef", "sourceManifestDigest", "configDigest",
            "platform", "purpose", "sourceManifestFile",
        }
        if set(item) - required:
            fail("unknown image metadata fields")
        missing = required - set(item)
        if missing:
            fail(f"image {item.get('id', '<unknown>')} is missing fields: {sorted(missing)}")
        image_id = item["id"]
        if not isinstance(image_id, str) or not re.fullmatch(r"[a-z][a-z0-9_.-]*", image_id) or image_id in image_ids:
            fail(f"invalid or duplicate image id: {image_id!r}")
        image_ids.add(image_id)
        archive = safe_archive_path(item["archive"], input_root)
        if item["platform"] != expected_platform:
            fail(f"image {image_id} platform {item['platform']!r} does not match package {expected_platform}")
        if item["purpose"] not in PURPOSES:
            fail(f"image {image_id} has invalid purpose: {item['purpose']!r}")
        archive_ref = validate_image_ref(item["archiveRef"], f"image {image_id}.archiveRef")
        source_manifest = validate_digest(item["sourceManifestDigest"], f"image {image_id}.sourceManifestDigest")
        config_digest = validate_digest(item["configDigest"], f"image {image_id}.configDigest")
        inspect_archive(archive, item, input_root)
        image_tag = archive_ref.rsplit(":", 1)[1]
        package_name = f"{image_id}-{image_tag}-{args.arch}.tar"
        target_archive = Path("images") / package_name
        copied_archives.append((archive, target_archive))
        image_items[image_id] = {"archive": target_archive.as_posix(),
                                 "archiveSha256": sha256_file(archive), "archiveRef": archive_ref,
                                 "sourceManifestDigest": source_manifest, "configDigest": config_digest,
                                 "platform": expected_platform, "purpose": item["purpose"]}

    for component, refs in components.items():
        if not isinstance(component, str) or not isinstance(refs, list) or not refs:
            fail(f"component {component!r} must map to a non-empty image ID list")
        for image_id in refs:
            if image_id not in image_ids:
                fail(f"component {component} references unknown image ID {image_id}")

    package_name = f"consumer-cce-{args.version}-{args.arch}"
    args.output_dir.mkdir(parents=True, exist_ok=True)
    if args.output_dir.is_symlink():
        fail("output directory cannot be a symbolic link")
    destination = args.output_dir.resolve() / package_name
    if destination.exists() or destination.is_symlink():
        fail(f"output directory already exists: {destination}")
    destination.mkdir(parents=True)
    try:
        image_template = yaml.safe_load((cce_root / "resolved-images.example.yaml").read_text())
        declared_ids = image_template["global"]["resolvedImages"]
        if image_ids != set(declared_ids):
            fail("image IDs must exactly cover the release image mapping template")
        chart_source = cce_root / "chart"
        copy_tree(chart_source, destination / "deploy" / "chart")
        chart_file = destination / "deploy" / "chart" / "Chart.yaml"
        if chart.get("dependencies"):
            fail("chart dependencies require an explicit vendored dependency audit before packaging")
        chart["appVersion"] = args.version
        chart.setdefault("annotations", {})["consumer.cce/platform"] = RELEASE_PLATFORMS[args.arch]
        chart_file.write_text(yaml.safe_dump(chart, sort_keys=False), encoding="utf-8")
        copy_tree(cce_root / "lib", destination / "deploy" / "lib")
        shutil.copy2(cce_root.parent / "opsctl-lib" / "synthetic_chat.py",
                     destination / "deploy" / "lib" / "synthetic_chat.py")
        repository = cce_root.parents[2]
        for notice in ("LICENSE", "NOTICE"):
            source = repository / notice
            if source.is_symlink() or not source.is_file() or not source.stat().st_size:
                fail(f"required notice is missing or empty: {notice}")
            shutil.copy2(source, destination / notice)
        for tool_name in ("maintenance.py", "sandbox_probe.py"):
            tool_source = cce_root / tool_name
            if tool_source.is_symlink() or not tool_source.is_file():
                fail(f"{tool_name} is missing or unsafe")
            shutil.copy2(tool_source, destination / "deploy" / tool_name)
        for required in ("install-cce.sh", "values.example.yaml", "resolved-images.example.yaml",
                         "storage-inventory.yaml", "endpoints.yaml"):
            source = cce_root / required
            if source.is_symlink() or not source.is_file():
                fail(f"required CCE delivery file is missing: {source}")
            target = destination / "deploy" / required
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
        examples = cce_root / "examples"
        if examples.is_dir():
            copy_tree(examples, destination / "deploy" / "examples")
        docs_source = cce_root / "docs"
        copy_tree(docs_source, destination / "docs")
        for archive, relative_target in copied_archives:
            target = destination / relative_target
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(archive, target)

        release = {"schemaVersion": "cce-release/v1", "releaseVersion": args.version,
                   "chartVersion": chart_version, "platform": RELEASE_PLATFORMS[args.arch],
                   "components": components, "images": image_items}
        (destination / "release.yaml").write_text(
            yaml.safe_dump(release, sort_keys=False, allow_unicode=True), encoding="utf-8"
        )
        checksum_lines = []
        for path in sorted(p for p in destination.rglob("*") if p.is_file() and p.name != "checksums.sha256"):
            checksum_lines.append(f"{sha256_file(path)}  {path.relative_to(destination).as_posix()}")
        (destination / "checksums.sha256").write_text("\n".join(checksum_lines) + "\n", encoding="utf-8")
    except Exception:
        shutil.rmtree(destination, ignore_errors=True)
        raise
    sys.stdout.write(f"{destination}\n")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError, tarfile.TarError, KeyError, TypeError) as exc:
        logging.basicConfig(format="%(message)s")
        logging.error("package_release.py: error: %s", exc)
        raise SystemExit(2) from exc
