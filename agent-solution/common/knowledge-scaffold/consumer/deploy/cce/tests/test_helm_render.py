# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Render checks use synthetic deployment settings and require a local Helm binary."""
import os
from pathlib import Path
import shutil
import subprocess

import pytest
import yaml

ROOT = Path(__file__).parents[1]
HELM = os.environ.get("HELM_BIN") or shutil.which("helm")
pytestmark = pytest.mark.skipif(not HELM, reason="Helm is required for chart rendering")


def render(*extra):
    result = subprocess.run(
        [HELM, "template", "consumer-demo", str(ROOT / "chart"), "--namespace", "consumer-demo",
         "-f", str(ROOT / "values.example.yaml"), "-f", str(ROOT / "resolved-images.example.yaml"), *extra],
        text=True, capture_output=True,
    )
    assert result.returncode == 0, result.stderr
    return list(filter(None, yaml.safe_load_all(result.stdout)))


def test_standard_render_preserves_existing_resources_and_runtime_topology():
    objects = render()
    created_kinds = {item["kind"] for item in objects}
    assert not {"PersistentVolume", "PersistentVolumeClaim", "Secret", "Job"}.intersection(created_kinds)
    deployments = [item for item in objects if item["kind"] == "Deployment"]
    assert len(deployments) == 3
    assert not any(item["metadata"]["name"].endswith("-ortools-solver") for item in objects)
    ingress = next(item for item in objects if item["kind"] == "Ingress")
    assert [p["path"] for p in ingress["spec"]["rules"][0]["http"]["paths"]] == ["/"]
    runtime = next(item for item in deployments if item["metadata"]["name"].endswith("-runtime"))
    assert {c["name"] for c in runtime["spec"]["template"]["spec"]["containers"]} == {"backend", "mcp", "jiuwenbox"}
    assert runtime["spec"]["strategy"]["type"] == "Recreate"
    volumes = {v["name"]: v for v in runtime["spec"]["template"]["spec"]["volumes"]}
    assert "persistentVolumeClaim" in volumes["runtime"]
    assert "solver-token" not in volumes
    backend = runtime["spec"]["template"]["spec"]["containers"][0]
    assert not any(item["name"].startswith("SOLVER_") for item in backend["env"])
    assert all("emptyDir" in volumes[name] for name in ("socket", "attestation", "artifacts"))
    auth = next(item for item in deployments if item["metadata"]["name"].endswith("-auth"))
    assert "persistentVolumeClaim" in auth["spec"]["template"]["spec"]["volumes"][0]
    for deployment in deployments:
        for container in deployment["spec"]["template"]["spec"]["containers"]:
            assert "@sha256:" in container["image"]
            assert container["imagePullPolicy"] == "IfNotPresent"


def test_mcp_uses_separate_https_ingress_and_listener():
    objects = render(
        "--set", "global.access.mcp.enabled=true",
        "--set", "global.access.mcp.listenerPort=8443",
        "--set", "global.access.mcp.tlsSecretName=mcp-tls",
        "--set", "global.access.mcp.routes[0].id=mcp",
        "--set", "global.access.mcp.routes[0].host=",
        "--set", "global.access.mcp.routes[0].path=/",
        "--set", "global.access.mcp.routes[0].pathType=Prefix",
        "--set", "consumer.mcp.publicBaseUrl=https://mcp.example.com:8443",
    )
    ingresses = [item for item in objects if item["kind"] == "Ingress"]
    assert {item["metadata"]["name"] for item in ingresses} == {"consumer-demo", "consumer-demo-mcp"}
    web = next(item for item in ingresses if item["metadata"]["name"] == "consumer-demo")
    mcp = next(item for item in ingresses if item["metadata"]["name"] == "consumer-demo-mcp")
    assert web["metadata"]["annotations"]["kubernetes.io/elb.port"] == "443"
    assert mcp["metadata"]["annotations"]["kubernetes.io/elb.port"] == "8443"
    assert mcp["spec"]["tls"] == [{"secretName": "mcp-tls"}]
    backend = mcp["spec"]["rules"][0]["http"]["paths"][0]["backend"]
    assert backend == {"service": {"name": "consumer-demo-mcp", "port": {"number": 7488}}}


def test_cce_startup_adapter_is_limited_to_jiuwenbox():
    objects = render()
    deployments = [item for item in objects if item["kind"] == "Deployment"]
    runtime = next(item for item in deployments if item["metadata"]["name"].endswith("-runtime"))
    pod = runtime["spec"]["template"]["spec"]
    containers = {item["name"]: item for item in pod["containers"]}
    sandbox = containers["jiuwenbox"]
    assert sandbox["command"] == ["/usr/local/bin/onto-jiuwenbox-cce-entrypoint"]
    assert sandbox["args"] == ["python3", "-m", "jiuwenbox.server.launcher"]
    assert set(sandbox["securityContext"]["capabilities"]["add"]) == {"SYS_ADMIN", "NET_ADMIN"}
    assert sandbox["securityContext"].get("privileged", False) is False
    assert sandbox["securityContext"].get("procMount", "Default") == "Default"
    assert pod.get("hostNetwork", False) is False
    assert pod.get("hostPID", False) is False
    assert "command" not in containers["backend"]
    assert containers["mcp"]["command"] == ["python", "-m", "api.protocols.mcp.server"]


def test_upgrade_gate_disconnects_every_service_without_relabeling_pods():
    normal, closed = render(), render("--set", "maintenanceGate=closed")
    for objects, expected in ((normal, "open"), (closed, "closed")):
        services = [item for item in objects if item["kind"] == "Service"]
        deployments = [item for item in objects if item["kind"] == "Deployment"]
        assert len(services) == 5
        for service in services:
            assert service["spec"]["selector"]["consumer.cce/traffic"] == expected
        for deployment in deployments:
            assert deployment["spec"]["template"]["metadata"]["labels"]["consumer.cce/traffic"] == "open"
            assert "consumer.cce/traffic" not in deployment["spec"]["selector"]["matchLabels"]
    assert not any(item["kind"] in {"VolumeSnapshot", "VolumeSnapshotContent"} for item in closed)


def test_restore_check_mounts_solver_volume():
    objects = render("--set", "maintenance.enabled=true", "--set", "maintenance.component=solver",
                     "--set", "maintenance.operationId=restore-demo", "--set", "maintenance.action=initialize",
                     "--set", "solver.persistence.existingClaim=solver-restored",
                     "--set", "solver.nodeSelector.pool=solver", "--set", "maintenance.command[0]=python")
    job = next(item for item in objects if item['kind'] == 'Job')
    pod = job['spec']['template']['spec']
    assert pod['volumes'][0]['persistentVolumeClaim']['claimName'] == 'solver-restored'
    assert pod['nodeSelector']['pool'] == 'solver'
