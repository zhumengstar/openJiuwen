# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Minimal synthetic Docker-save archive for the complete packaging test."""
import hashlib
import io
import json
import tarfile


def docker_save(path, reference, *, arch="amd64"):
    layer = b"synthetic layer"
    config = json.dumps({
        "os": "linux", "architecture": arch,
        "rootfs": {"type": "layers", "diff_ids": [digest(layer)]},
    }).encode()
    manifest = json.dumps([{
        "Config": "config.json", "RepoTags": [reference], "Layers": ["layer.tar"],
    }]).encode()
    with tarfile.open(path, "w") as archive:
        for name, data in [("manifest.json", manifest), ("config.json", config), ("layer.tar", layer)]:
            entry = tarfile.TarInfo(name)
            entry.size = len(data)
            archive.addfile(entry, io.BytesIO(data))
    return config, layer


def digest(data):
    return "sha256:" + hashlib.sha256(data).hexdigest()


def source_manifest(config, layer):
    return json.dumps({"schemaVersion": 2, "config": {"digest": digest(config)},
                       "layers": [{"digest": digest(layer)}]}).encode()
