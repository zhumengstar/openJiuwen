# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic cluster adapter tests; never invoke an actual Kubernetes client."""
import json
import re
from datetime import datetime, timezone

import pytest
import yaml

from cce_internal_access import internal
from cluster import Cluster, ClusterError


def cluster():
    return Cluster("synthetic-context", "synthetic-namespace", "consumer-demo", "operation-1", 2)


def test_live_same_operation_holder_is_not_stolen(monkeypatch):
    instance = cluster()
    held = {"metadata": {"resourceVersion": "1"}, "spec": {"holderIdentity": "parent"}}
    monkeypatch.setattr(instance, "get", lambda *args, **kwargs: held)
    with pytest.raises(ClusterError):
        internal(instance).claim_lease(instance.namespace, instance.release + "-cce-operation", "parent")


def test_expired_lease_can_be_reclaimed_with_resource_version_cas(monkeypatch):
    instance = cluster()
    calls = []
    old = {
        "metadata": {"resourceVersion": "7", "labels": {}},
        "spec": {"holderIdentity": "dead", "renewTime": "2000-01-01T00:00:00Z",
                 "leaseDurationSeconds": 1, "leaseTransitions": 2},
    }
    monkeypatch.setattr(instance, "get", lambda *a, **k: old)
    monkeypatch.setattr(instance, "kubectl", lambda *a, **k: calls.append((a, k)))
    internal(instance).claim_lease("synthetic-namespace", "consumer-demo-cce-operation", "new-holder")
    document = json.loads(calls[0][1]["input_text"])
    assert calls[0][0][0] == "replace" and "resourceVersion" in document["metadata"]
    assert_lease_timestamp(document["spec"]["acquireTime"])
    assert_lease_timestamp(document["spec"]["renewTime"])


def assert_lease_timestamp(value):
    assert re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{6}Z", value)
    assert datetime.fromisoformat(value.replace("Z", "+00:00")).tzinfo == timezone.utc


@pytest.mark.parametrize("exists", [False, True])
def test_ingress_validation_only_defers_missing_rendered_service(monkeypatch, exists):
    instance = cluster()
    calls = []
    monkeypatch.setattr(instance, "get", lambda *a, **k: {} if exists else None)
    monkeypatch.setattr(instance, "kubectl", lambda *a, **k: calls.append((a, k)))
    documents = [
        {"apiVersion": "v1", "kind": "Service", "metadata": {"name": "frontend"},
         "spec": {"ports": [{"port": 80}]}},
        {"apiVersion": "networking.k8s.io/v1", "kind": "Ingress", "metadata": {"name": "entry"},
         "spec": {"defaultBackend": {"service": {"name": "frontend", "port": {"number": 80}}}}},
    ]
    instance.validate_manifests(yaml.safe_dump_all(documents), allow_ingress_backend_missing=True)
    assert len(calls) == (1 if exists else 2)
    assert "--dry-run=server" in calls[0][0]
    if not exists:
        assert "--dry-run=client" in calls[1][0]
    documents[0]["spec"]["ports"][0]["port"] = 81
    if not exists:
        with pytest.raises(ClusterError, match="Ingress backend"):
            instance.validate_manifests(yaml.safe_dump_all(documents), allow_ingress_backend_missing=True)
        with pytest.raises(ClusterError, match="Ingress backend"):
            instance.validate_manifests(yaml.safe_dump(documents[1]), allow_ingress_backend_missing=True)


def test_solver_preflight_checks_claim_secret_and_node_topology(monkeypatch):
    from types import SimpleNamespace

    instance = cluster()
    values = {section: {"persistence": {"existingClaim": section}}
              for section in ("consumer", "sharedAuth", "solver")}
    values["solver"].update(enabled=True, tokenSecret={"name": "solver-token", "key": "token"})
    node = {"metadata": {"name": "worker-demo", "labels": {"kubernetes.io/arch": "amd64"}},
            "status": {"conditions": [{"type": "Ready", "status": "True"}]}}
    objects = {("secret", "solver-token"): {"data": {"token": "c3ludGhldGlj"}}}
    for section in values:
        objects["pvc", section] = {"metadata": {"uid": section}, "status": {"phase": "Bound"},
                                   "spec": {"accessModes": ["ReadWriteOnce"], "volumeName": section}}
        objects["persistentvolume", section] = {
            "spec": {"claimRef": {"name": section, "uid": section, "namespace": instance.namespace}}}

    def get_resource(kind, name, **kwargs):
        assert (kind, name) in objects
        return objects.get((kind, name))

    monkeypatch.setattr(instance, "get", get_resource)
    monkeypatch.setattr(instance, "kubectl", lambda *a, **kw: SimpleNamespace(stdout=json.dumps({"items": [node]})))
    monkeypatch.setattr(instance, "_check_ingress_conflicts", lambda *a: None)
    assert len(instance.preflight(values, {"platform": "linux-amd64"})["pvcs"]) == 3
    values["solver"]["nodeSelector"] = {"kubernetes.io/hostname": "missing-node"}
    with pytest.raises(ClusterError, match="topology"):
        instance.preflight(values, {"platform": "linux-amd64"})
    values["solver"]["nodeSelector"] = {}
    objects["secret", "solver-token"]["data"] = {"wrong-key": "c3ludGhldGlj"}
    with pytest.raises(ClusterError, match="Secret key"):
        instance.preflight(values, {"platform": "linux-amd64"})


def test_solver_mount_identity_is_checked_before_reopening(monkeypatch):
    from types import SimpleNamespace

    instance = cluster()
    specs = {}
    for component, containers in (("runtime", {"backend": "/app/.onto-runtime", "mcp": "/app/.onto-runtime"}),
                                  ("auth", {"auth-server": "/data"}),
                                  ("ortools-solver", {"ortools-solver": "/var/lib/ortools-solver"})):
        specs[component] = {"volumes": [{"name": "data", "persistentVolumeClaim": {"claimName": component}}],
                            "containers": [{"name": name, "volumeMounts": [{"name": "data", "mountPath": path}]}
                                           for name, path in containers.items()]}

    def get_spec(component):
        assert component in specs
        return specs.get(component)

    monkeypatch.setattr(instance, "get", lambda kind, name: {
        "spec": {"template": {"spec": get_spec(name.removeprefix(instance.release + "-"))}}})
    monkeypatch.setattr(instance, "kubectl", lambda *args, **kw: SimpleNamespace(stdout=json.dumps({
        "items": [{"spec": get_spec(args[args.index("-l") + 1].rsplit("=", 1)[-1])}]})))
    instance.assert_data_mounts(["runtime", "auth", "ortools-solver"])
    get_spec("ortools-solver")["volumes"][0]["persistentVolumeClaim"]["claimName"] = "other-claim"
    with pytest.raises(ClusterError, match="original PVC"):
        instance.assert_data_mounts(["runtime", "auth", "ortools-solver"])
