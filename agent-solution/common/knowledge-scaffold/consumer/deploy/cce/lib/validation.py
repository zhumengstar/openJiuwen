# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Offline validation and safe lifecycle entry point for the consumer CCE package."""
from __future__ import annotations

import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from typing import Any
from urllib.parse import urlparse

try:
    import yaml
except ImportError as exc:  # pragma: no cover
    raise ImportError("PyYAML is required by install-cce.sh") from exc

ACTIONS = {"plan", "preflight", "install", "upgrade", "status", "verify",
           "logs", "uninstall", "backup", "rollback", "restore", "synthetic-chat"}
ERRORS = {"CONFIG_INVALID", "INCOMPATIBLE_VERSION", "RESOURCE_NOT_READY",
          "LOCK_CONFLICT", "MIGRATION_FAILED", "TIMEOUT", "INTERNAL_ERROR"}
DIGEST = re.compile(r"^[^/\s]+/[^\s@]+@sha256:[0-9a-f]{64}$")
SAFE_NAME = re.compile(r"^[a-z0-9]([-a-z0-9]*[a-z0-9])?$")


def load_yaml(path: Path) -> dict[str, Any]:
    if not path.is_file() or path.is_symlink():
        raise ValueError(f"missing configuration file: {path.name}")
    value = yaml.safe_load(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError(f"configuration must be a mapping: {path.name}")
    return value


def safe_relative(path: str) -> Path:
    candidate = Path(path)
    if candidate.is_absolute() or ".." in candidate.parts:
        raise ValueError("release file path escapes package")
    return candidate


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_checksums(root: Path) -> None:
    checksum_file = root / "checksums.sha256"
    if not checksum_file.is_file() or checksum_file.is_symlink():
        raise ValueError("checksums.sha256 is required")
    if any(path.is_symlink() for path in root.rglob("*")):
        raise ValueError("release must not contain symlinks")
    seen: set[str] = set()
    for number, line in enumerate(checksum_file.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        fields = line.split(maxsplit=1)
        if len(fields) != 2 or not re.fullmatch(r"[0-9a-f]{64}", fields[0]):
            raise ValueError(f"invalid checksum record at line {number}")
        relative = fields[1].removeprefix("*")
        target = safe_relative(relative)
        if relative == "checksums.sha256" or relative in seen:
            raise ValueError("checksums.sha256 contains duplicate or self entry")
        seen.add(relative)
        file_path = root / target
        if (not file_path.is_file()
                or any(parent.is_symlink() for parent in [file_path, *file_path.parents] if parent != root.parent)
                or sha256(file_path) != fields[0]):
            raise ValueError(f"checksum mismatch: {relative}")

    delivered = set()
    for path in root.rglob("*"):
        if path.is_file() and path.name != "checksums.sha256":
            delivered.add(str(path.relative_to(root)))
    if seen != delivered:
        raise ValueError("checksum inventory does not cover the complete package")


def validate_release(root: Path, release: dict[str, Any], resolved: dict[str, Any], values: dict[str, Any]) -> None:
    if release.get("schemaVersion") != "cce-release/v1":
        raise ValueError("unsupported release schema")
    for key in ("releaseVersion", "chartVersion", "platform", "components", "images"):
        if key not in release:
            raise ValueError(f"release field is required: {key}")
    if release["platform"] not in ("linux-amd64", "linux-arm64"):
        raise ValueError("release platform must be linux-amd64 or linux-arm64")
    images = release["images"]
    if not isinstance(images, dict) or not images:
        raise ValueError("release images must be a non-empty mapping")
    actual = resolved.get("global", {}).get("resolvedImages") if isinstance(resolved, dict) else None
    if not isinstance(actual, dict):
        raise ValueError("resolvedImages mapping is required")
    for image_id, metadata in images.items():
        if not isinstance(metadata, dict):
            raise ValueError(f"invalid image metadata: {image_id}")
        for key in ("archive", "archiveSha256", "sourceManifestDigest", "configDigest", "platform", "purpose"):
            if key not in metadata:
                raise ValueError(f"image {image_id} missing {key}")
        archive = safe_relative(str(metadata["archive"]))
        archive_path = root / archive
        if not archive_path.is_file() or archive_path.is_symlink():
            raise ValueError(f"image archive is missing: {image_id}")
        if sha256(archive_path) != metadata["archiveSha256"]:
            raise ValueError(f"image archive checksum mismatch: {image_id}")
        reference = actual.get(image_id)
        if not isinstance(reference, str) or not DIGEST.fullmatch(reference):
            raise ValueError(f"resolved image must be a full digest reference: {image_id}")
    expected_images = set(images)
    if values.get("solver", {}).get("enabled"):
        expected_images.add("ortools-solver")
        if not isinstance(actual.get("ortools-solver"), str) or not DIGEST.fullmatch(actual["ortools-solver"]):
            raise ValueError("enabled solver requires a full ortools-solver digest reference")
    if set(actual) != expected_images:
        raise ValueError("resolved image IDs must match release images and enabled optional components")
    if set(resolved) != {"global"} or set(resolved["global"]) != {"resolvedImages"}:
        raise ValueError("resolved-images file may only contain global.resolvedImages")
    if "resolvedImages" in values.get("global", {}):
        raise ValueError("deployment values must not contain resolvedImages")
    if values.get("maintenanceGate", "open") != "open":
        raise ValueError("maintenanceGate is controlled by the upgrade command")
    if "backupExistingClaim" in values.get("maintenance", {}):
        raise ValueError(
            "maintenance.backupExistingClaim is no longer supported; configure upgradeBackup snapshot classes"
        )
    if values.get("maintenance", {}).get("enabled") or values.get("checks", {}).get("enabled"):
        raise ValueError("maintenance/check Jobs are controlled by the command")
    if (values.get("consumer", {}).get("persistence", {}).get("existingClaim")
            == values.get("sharedAuth", {}).get("persistence", {}).get("existingClaim")):
        raise ValueError("runtime and auth require distinct PVCs")
    global_values = values.get("global")
    if not isinstance(global_values, dict):
        raise ValueError("global values are required")
    if global_values.get("clusterFlavor") not in ("standard", "turbo"):
        raise ValueError("global.clusterFlavor must be standard or turbo")
    image_delivery = global_values.get("imageDelivery", {})
    if not isinstance(image_delivery.get("pullSecretNames"), list):
        raise ValueError("global.imageDelivery.pullSecretNames must be an array")
    for path in (("consumer", "persistence", "existingClaim"), ("sharedAuth", "persistence", "existingClaim")):
        value: Any = values
        for part in path:
            if not isinstance(value, dict) or not value.get(part):
                raise ValueError("required existing PVC is missing")
            value = value[part]
    auth = global_values.get("auth")
    integration = global_values.get("integration", {})
    access = global_values.get("access")
    if not isinstance(auth, dict) or not auth.get("issuer") or not auth.get("audience"):
        raise ValueError("global.auth.issuer and audience are required")
    secret = integration.get("serviceTokenSecret") if isinstance(integration, dict) else None
    if not isinstance(secret, dict) or not secret.get("name") or not secret.get("key"):
        raise ValueError("service token Secret reference is required")
    if not isinstance(access, dict) or not access.get("elb", {}).get("id") or not access.get("listenerPort"):
        raise ValueError("global.access ELB and listenerPort are required")
    protocol = str(access.get("protocol", "HTTPS")).upper()
    if protocol not in ("HTTP", "HTTPS"):
        raise ValueError("global.access.protocol must be HTTP or HTTPS")
    if protocol == "HTTPS" and not access.get("tlsSecretName"):
        raise ValueError("TLS Secret is required for HTTPS")
    routes = access.get("routes")
    if not isinstance(routes, list) or not routes:
        raise ValueError("global.access.routes is required")
    mcp_access = access.get("mcp", {})
    if not isinstance(mcp_access, dict):
        raise ValueError("global.access.mcp must be an object")
    if mcp_access.get("enabled"):
        if str(mcp_access.get("listenerPort", "")) == str(access.get("listenerPort", "")):
            raise ValueError("MCP must use a listener port different from the web listener")
        if not mcp_access.get("tlsSecretName"):
            raise ValueError("MCP HTTPS requires a TLS Secret")
        mcp_routes = mcp_access.get("routes")
        if not isinstance(mcp_routes, list) or not mcp_routes:
            raise ValueError("global.access.mcp.routes is required when MCP is enabled")
        public_url = str(values.get("consumer", {}).get("mcp", {}).get("publicBaseUrl", ""))
        parsed_url = urlparse(public_url)
        if parsed_url.scheme != "https" or not parsed_url.hostname:
            raise ValueError("External MCP requires consumer.mcp.publicBaseUrl using an HTTPS URL")
        listener_port = int(mcp_access.get("listenerPort"))
        if (parsed_url.port if parsed_url.port is not None else 443) != listener_port:
            raise ValueError("consumer.mcp.publicBaseUrl port must match global.access.mcp.listenerPort")

    validate_optional_features(values)


def validate_optional_features(values: dict[str, Any]) -> None:
    """Validate optional deployment inputs before contacting the cluster."""
    auth = values.get("sharedAuth", {})
    for field, default, minimum, maximum in (
            ("userMaxCount", 0, 0, None), ("accessTtlSeconds", 900, 60, 3600),
            ("refreshTtlSeconds", 259200, 60, None)):
        value = auth.get(field, default)
        if not isinstance(value, int) or isinstance(value, bool):
            raise ValueError(f"sharedAuth.{field} is outside the supported integer range")
        if value < minimum or (maximum is not None and value > maximum):
            raise ValueError(f"sharedAuth.{field} is outside the supported integer range")
    protocols = values.get("global", {}).get("access", {}).get("protocols", {})
    if not isinstance(protocols, dict) or not isinstance(protocols.get("enabled", False), bool):
        raise ValueError("global.access.protocols.enabled must be a boolean")
    proxies = protocols.get("forwardedAllowIps", "")
    if not isinstance(proxies, str):
        raise ValueError("protocols.forwardedAllowIps must be a string")
    if proxies:
        for proxy in proxies.split(","):
            network = ipaddress.ip_network(proxy.strip(), strict=False)
            if network.prefixlen == 0:
                raise ValueError("forwardedAllowIps must restrict trust to the ingress proxies")
    access = values.get("global", {}).get("access", {})
    if protocols.get("enabled"):
        if not any(route.get("endpointId") == "frontend" for route in access.get("routes", [])):
            raise ValueError("protocol routes require a frontend ingress rule")
        reserved = ("/a2a", "/acp", "/.well-known/agent-card.json", "/.well-known/a2a/agent-card.json")
        for route in access.get("routes", []):
            path = route.get("path", "").rstrip("/")
            if any(path == prefix or path.startswith(prefix + "/") for prefix in reserved):
                raise ValueError("web routes conflict with the enabled protocol paths")
        if access.get("protocol", "HTTPS") == "HTTPS" and not proxies:
            raise ValueError("HTTPS protocol discovery requires trusted ingress proxy addresses in forwardedAllowIps")
    solver = values.get("solver", {})
    if not isinstance(solver, dict) or not isinstance(solver.get("enabled", False), bool):
        raise ValueError("solver.enabled must be a boolean")
    if not solver.get("enabled"):
        return
    if (solver.get("defaultBindingEnabled") and
            solver.get("bindingRevisionId", "connector-binding-unconfigured") != "connector-binding-unconfigured"):
        raise ValueError("solver default binding requires dynamic bindingRevisionId")
    claim = solver.get("persistence", {}).get("existingClaim")
    existing = {values.get("consumer", {}).get("persistence", {}).get("existingClaim"),
                auth.get("persistence", {}).get("existingClaim")}
    if not isinstance(claim, str) or not claim or claim in existing:
        raise ValueError("solver requires a distinct existing PVC")
    secret = solver.get("tokenSecret", {})
    if not isinstance(secret, dict) or not secret.get("name") or not secret.get("key"):
        raise ValueError("solver.tokenSecret name and key are required")


def endpoints(root: Path, release_name: str, namespace: str) -> list[dict[str, Any]]:
    data = load_yaml(root / "deploy" / "endpoints.yaml")
    if data.get("schemaVersion") != "cce-endpoints/v1" or not isinstance(data.get("endpoints"), list):
        raise ValueError("invalid endpoint registry")
    result = []
    for item in data["endpoints"]:
        if not isinstance(item, dict) or not item.get("id") or not item.get("serviceNameSuffix"):
            raise ValueError("invalid endpoint entry")
        result.append({
            "id": item["id"],
            "serviceName": f"{release_name[:40].rstrip(chr(45))}-{item['serviceNameSuffix']}",
            "namespace": namespace, "port": item.get("port"),
            "protocol": item.get("protocol"), "apiVersion": item.get("apiVersion"),
        })
    return result


def run_command(args: list[str], timeout: int, *, capture: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        args, text=True, stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.PIPE if capture else None, timeout=timeout, check=False,
    )


def render(root: Path, release_name: str, namespace: str, values_file: Path, resolved_file: Path, timeout: int) -> str:
    chart = root / "deploy" / "chart"
    if not chart.is_dir():
        raise ValueError("deploy/chart is missing")
    result = run_command(["helm", "template", release_name, str(chart), "--namespace", namespace,
                         "--values", str(values_file), "--values", str(resolved_file), "--include-crds"], timeout)
    if result.returncode:
        raise ValueError("Helm rendering failed; check the chart schema and deployment values")
    return result.stdout
