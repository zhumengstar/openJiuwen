# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Optional CCE features use synthetic resources and the common Helm renderer."""
import pytest

from test_helm_render import pytestmark, render
from validation import validate_optional_features


def resource(objects, kind, suffix=""):
    for item in objects:
        if item["kind"] == kind and item["metadata"]["name"] == "consumer-demo" + suffix:
            return item
    raise AssertionError(f"missing {kind}: consumer-demo{suffix}")


def pod(objects, suffix):
    return resource(objects, "Deployment", suffix)["spec"]["template"]["spec"]


@pytest.mark.parametrize("protocol,port", [("HTTP", 80), ("HTTPS", 443)])
def test_enabled_features_render_with_shared_entry_and_independent_storage(protocol, port):
    objects = render(
        "--set", f"global.access.protocol={protocol},global.access.listenerPort={port}",
        "--set", "global.access.protocols.enabled=true,global.access.protocols.forwardedAllowIps=192.0.2.0/24",
        "--set", "solver.enabled=true,maintenanceGate=closed,solver.persistence.existingClaim=solver-state",
        "--set", "solver.tokenSecret.name=solver-credentials,solver.tokenSecret.key=token",
        "--set", "sharedAuth.userMaxCount=12,sharedAuth.accessTtlSeconds=600,sharedAuth.refreshTtlSeconds=86400",
        "--set", "global.resolvedImages.ortools-solver=registry.example.com/solver@sha256:" + "a" * 64,
    )
    auth = {item["name"]: item.get("value") for item in pod(objects, "-auth")["containers"][0]["env"]}
    fields = ("AUTH_USER_MAX_COUNT", "AUTH_ACCESS_TTL_SECONDS", "AUTH_REFRESH_TTL_SECONDS")
    assert tuple(auth[name] for name in fields) == ("12", "600", "86400")
    paths = {item["path"]: item for item in resource(objects, "Ingress")["spec"]["rules"][0]["http"]["paths"]}
    for path in ("/.well-known/agent-card.json", "/.well-known/a2a/agent-card.json", "/a2a", "/acp"):
        assert paths[path]["backend"] == {"service": {"name": "consumer-demo-backend", "port": {"number": 5055}}}
    volumes = {item["name"]: item for item in pod(objects, "-ortools-solver")["volumes"]}
    assert not pod(objects, "-ortools-solver")["containers"][0].get("resources")
    assert volumes["state"]["persistentVolumeClaim"]["claimName"] == "solver-state"
    runtime = pod(objects, "-runtime")
    token = next(item for item in runtime["volumes"] if item["name"] == "solver-token")
    assert token["secret"] == volumes["solver-token"]["secret"]
    env = {item["name"]: item.get("value") for item in runtime["containers"][0]["env"]}
    assert env["SOLVER_DEFAULT_BINDING_ENDPOINT"] == "http://consumer-demo-ortools-solver:8080"
    assert env["FORWARDED_ALLOW_IPS"] == "192.0.2.0/24"
    service = resource(objects, "Service", "-ortools-solver")["spec"]
    assert service["type"] == "ClusterIP"
    assert service["selector"]["consumer.cce/traffic"] == "closed"


def test_protocol_proxy_trust():
    access = {"protocol": "HTTP", "routes": [{"endpointId": "frontend"}], "protocols": {"enabled": True}}
    values = {"global": {"access": access}}
    validate_optional_features(values)
    access["protocol"] = "HTTPS"
    for proxies in ("", "*", "0.0.0.0/0"):
        access["protocols"]["forwardedAllowIps"] = proxies
        with pytest.raises(ValueError):
            validate_optional_features(values)
    access["protocols"]["forwardedAllowIps"] = "192.0.2.0/24"
    validate_optional_features(values)
