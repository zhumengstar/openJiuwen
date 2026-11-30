# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic drain and graceful shutdown safety checks."""
import io
import json
import sqlite3
import subprocess
import sys
from unittest.mock import Mock

import pytest

from cce_internal_access import internal
from cluster import ClusterError
from quiesce import Quiesce, SOLVER_DRAIN_PROBE


@pytest.mark.parametrize("busy", [None, "business", "patcher", "tool", "invalid"])
def test_drain_distinguishes_persistent_workers_and_business_work(busy):
    metrics = {
        "state": "ACCEPTING", "ready": True, "external_connections": 0,
        "supervisor": {"active_runs": 0, "active_derived": 2 + (busy == "business"),
                       "active_persistent_derived": 2, "active_business_derived": int(busy == "business")},
        "operation_patcher": {"pending_jobs": int(busy == "patcher")},
        **{name: {"running": 0, "unfinished": 0, "pending": 0}
           for name in ("short_io", "external_io", "tool_io")},
    }
    assert Quiesce.idle(metrics) is (busy not in ("business", "patcher"))
    metrics["dedicated_tool_io"] = {"running": 0, "unfinished": 0, "pending": int(busy == "tool")}
    if busy == "invalid":
        metrics["dedicated_tool_io"] = {"available": False}
        with pytest.raises(ClusterError):
            Quiesce.idle(metrics)
    else:
        assert Quiesce.idle(metrics) is (busy is None)


@pytest.mark.parametrize("evidence", ["clean", "missing-log", "killed", "wrong-pod"])
def test_shutdown_requires_matching_identity_and_completed_lifespan(monkeypatch, evidence):
    cluster = Mock(namespace="demo", release="consumer", context=None, timeout=0.1, assert_lock=Mock())
    controller = Quiesce(cluster)
    statuses = [{"name": name, "containerID": "container-" + name, "restartCount": 0,
                 "state": {"running": {"startedAt": "2026-01-01T00:00:00Z"}}}
                for name in ("backend", "mcp", "jiuwenbox")]
    pod = {"metadata": {"name": "runtime", "uid": "pod-runtime", "resourceVersion": "1",
                        "labels": {"app.kubernetes.io/component": "runtime"}},
           "status": {"containerStatuses": statuses}}
    controller.list_resources = Mock(return_value=[pod])
    controller.scale = Mock()

    class Process:
        def __init__(self, command, **kwargs):
            if "logs" in command:
                text = "" if evidence == "missing-log" else (
                    "Application shutdown complete.\nFinished server process [1]\n"
                )
            else:
                terminal = [{**item, "state": {"terminated": {"exitCode": 137 if evidence == "killed" else 0}}}
                            for item in statuses]
                text = json.dumps({"type": "MODIFIED", "object": {
                    "metadata": {"uid": "replacement" if evidence == "wrong-pod" else "pod-runtime"},
                    "status": {"containerStatuses": terminal}}}) + "\n"
            self.stdout, self.stderr = io.StringIO(text), io.StringIO("")
            self.poll = Mock(return_value=0)
            self.wait = Mock(return_value=0)

    monkeypatch.setattr("quiesce.subprocess.Popen", Process)
    state = {}
    if evidence == "clean":
        controller.stop_runtime({}, state)
        assert state.get("runtimeShutdown", {}).get("complete") is True
    else:
        with pytest.raises(ClusterError, match="shutdown evidence"):
            controller.stop_runtime({}, state)
        assert state.get("runtimeShutdown", {}).get("complete") is False


def test_solver_stays_reachable_until_runtime_stops_and_recovers_before_runtime():
    cluster = Mock(namespace="demo", release="consumer", timeout=1, assert_lock=Mock(), assert_claims_idle=Mock())
    controller = Quiesce(cluster)
    components = ("frontend", "runtime", "ortools-solver", "auth")
    state = {
        "helmRevision": 1, "claims": ["runtime", "auth", "solver"],
        "deployments": [{"name": "consumer-" + part, "uid": part, "replicas": 1} for part in components],
        "services": [{"name": "consumer-" + part, "uid": part,
                      "selector": {"app.kubernetes.io/component": part, "consumer.cce/traffic": "open"}}
                     for part in components],
    }
    changes = []

    def patch_selector(item, selector):
        changes.append(("gate", item["uid"], selector["consumer.cce/traffic"]))

    def scale(item, count):
        changes.append(("scale", item["uid"], count))

    def get_workload(kind, name):
        return {"metadata": {"uid": name.removeprefix("consumer-")}, "spec": {"replicas": 1}}

    def stop_runtime(item, *args):
        changes.append(("scale", "runtime", 0))

    controller.patch_selector = patch_selector
    controller.close(state)
    assert changes == [("gate", "frontend", "closed"), ("gate", "runtime", "closed")]
    internal(controller).assert_non_auth_closed = Mock()
    controller.drain = Mock()
    controller.drain_auth = Mock()
    controller.drain_solver = Mock()
    controller.scale = scale
    cluster.get.side_effect = get_workload
    controller.stop_runtime = stop_runtime
    controller.assert_closed = Mock()
    controller.stop(state)
    runtime_stop = changes.index(("scale", "runtime", 0))
    solver_close = changes.index(("gate", "ortools-solver", "closed"))
    solver_stop = changes.index(("scale", "ortools-solver", 0))
    auth_stop = changes.index(("scale", "auth", 0))
    assert runtime_stop < solver_close < solver_stop < auth_stop
    changes.clear()
    controller.revision = Mock(return_value=1)
    controller.restore(state)
    assert changes.index(("scale", "ortools-solver", 1)) < changes.index(("gate", "ortools-solver", "open"))
    assert changes.index(("gate", "ortools-solver", "open")) < changes.index(("scale", "runtime", 1))


def test_solver_drain_probe_reads_active_jobs_without_fencing_them(tmp_path):
    path = tmp_path / "attempts.sqlite3"
    with sqlite3.connect(path) as database:
        database.execute("CREATE TABLE attempts (status TEXT)")
        statuses = ("accepted", "running", "completed", "failed", "cancelled", "attempt_lost")
        database.executemany("INSERT INTO attempts VALUES (?)", [(value,) for value in statuses])
    result = subprocess.run([sys.executable, "-c", SOLVER_DRAIN_PROBE], check=True,
                            env={"ORTOOLS_SOLVER_STATE_DIR": str(tmp_path)}, capture_output=True, text=True)
    assert json.loads(result.stdout)["active_jobs"] == 2
    with sqlite3.connect(path) as database:
        assert database.execute("SELECT status FROM attempts LIMIT 2").fetchall() == [("accepted",), ("running",)]


def test_manual_partial_gate_requires_recorded_service_identity():
    controller = Quiesce(Mock(release="consumer", assert_lock=Mock()))
    service = {"metadata": {"name": "consumer-auth", "uid": "auth-demo"},
               "spec": {"selector": {"consumer.cce/traffic": "closed"}}}
    controller.list_resources = Mock(return_value=[service])
    original = {"services": [{"name": "consumer-auth", "uid": "auth-demo"}]}
    controller.assert_closed(original, allow_partial=True)
    with pytest.raises(ClusterError):
        controller.assert_closed(original)
    service["metadata"]["uid"] = "replacement"
    with pytest.raises(ClusterError):
        controller.assert_closed(original, allow_partial=True)
