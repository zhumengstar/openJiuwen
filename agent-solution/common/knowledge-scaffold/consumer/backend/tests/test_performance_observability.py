# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import asyncio

import pytest
from backend_synthetic_credentials import synthetic_secret


@pytest.fixture(autouse=True)
def metrics(monkeypatch):
    """A fresh, enabled registry so tests see only their own measurements."""
    from integration.observability import performance
    from integration.observability.metrics import MetricRegistry

    registry = MetricRegistry(enabled=lambda: True)
    monkeypatch.setattr(performance, "METRICS", registry)
    return registry


def _snapshot(registry, name):
    return [record for record in registry.snapshot() if record["name"] == name]


def test_request_timing_collector_is_allowlisted_aggregated_and_scoped():
    from integration.observability.performance import (
        get_server_timing_header,
        record_timing,
        request_performance_context,
    )

    assert record_timing("system_config", 99) is False
    assert get_server_timing_header() == ""

    with request_performance_context():
        assert record_timing("system_config", 1.25) is True
        assert record_timing("system_config", 2.75) is True
        assert record_timing("workspace_demo_secret_value", 500) is False
        assert get_server_timing_header() == "system_config;dur=4"

    assert get_server_timing_header() == ""


def test_server_timing_middleware_merges_existing_header_without_identity_values():
    from api.middleware import install_http_middleware
    from fastapi import FastAPI, Response
    from fastapi.testclient import TestClient
    from integration.observability.performance import record_timing

    app = FastAPI()
    install_http_middleware(app)

    @app.get("/items/{item_id}")
    async def timed_route(item_id: str):
        assert item_id == "route-secret-value"
        assert record_timing("system_config", 1.25) is True
        assert record_timing("system_config", 2.75) is True
        assert record_timing(item_id, 900) is False
        return Response(
            "ok",
            headers={"Server-Timing": "upstream;dur=2"},
        )

    with TestClient(app) as client:
        response = client.get(
            "/items/route-secret-value",
            headers={
                "Authorization": f"Bearer {synthetic_secret('performance_observability-credential-01')}",
                "X-Workspace-Id": "workspace-secret-value",
                "X-User-Id": "user-secret-value",
                "X-Run-Id": "run-secret-value",
            },
        )

    header = response.headers["server-timing"]
    assert header.startswith("upstream;dur=2, system_config;dur=4, request;dur=")
    private_values = (
        "route-secret-value",
        "request-secret-value",
        "workspace-secret-value",
        "user-secret-value",
        "run-secret-value",
    )
    assert all(value not in header for value in private_values)


def test_server_timing_context_is_cleared_when_request_is_cancelled():
    from api.middleware import ServerTimingMiddleware
    from integration.observability.performance import record_timing

    async def cancelled_app(_scope, _receive, _send):
        assert record_timing("system_config", 3) is True
        raise asyncio.CancelledError

    middleware = ServerTimingMiddleware(cancelled_app)

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(
            middleware(
                _http_scope("/cancelled"),
                _empty_receive,
                _discard_send,
            )
        )

    assert record_timing("system_config", 3) is False


def test_server_timing_context_is_isolated_between_concurrent_requests():
    from api.middleware import ServerTimingMiddleware
    from integration.observability.performance import record_timing

    first_recorded = asyncio.Event()
    release_first = asyncio.Event()

    async def concurrent_app(scope, _receive, send):
        if scope["path"] == "/first":
            assert record_timing("system_config", 5) is True
            first_recorded.set()
            await release_first.wait()
        else:
            await first_recorded.wait()
            assert record_timing("ontology_view", 7) is True
            release_first.set()
        await send(
            {
                "type": "http.response.start",
                "status": 200,
                "headers": [],
            }
        )
        await send({"type": "http.response.body", "body": b""})

    middleware = ServerTimingMiddleware(concurrent_app)

    async def run_requests():
        first_messages = []
        second_messages = []

        async def first_send(message):
            first_messages.append(message)

        async def second_send(message):
            second_messages.append(message)

        await asyncio.gather(
            middleware(_http_scope("/first"), _empty_receive, first_send),
            middleware(_http_scope("/second"), _empty_receive, second_send),
        )
        return first_messages, second_messages

    first_messages, second_messages = asyncio.run(run_requests())

    assert _server_timing_from_messages(first_messages).startswith("system_config;dur=5, request;dur=")
    assert _server_timing_from_messages(second_messages).startswith("ontology_view;dur=7, request;dur=")


def test_cache_metric_keeps_only_allowlisted_labels(metrics):
    from integration.observability import performance

    assert performance.record_cache_event("workspace_catalog", "hit") is True
    assert performance.record_cache_event("workspace_secret_value", "hit") is False
    assert performance.record_cache_event("workspace_catalog", "user_secret_value") is False

    [record] = _snapshot(metrics, "agent.cache.event.count")
    assert (record["value"], record["labels"]) == (1, {"cache_name": "workspace_catalog", "result": "hit"})


def test_real_cache_components_emit_outcomes_and_request_phase_headers(
    monkeypatch,
    metrics,
):
    from api.middleware import install_http_middleware
    from config import system_config as system_config_module
    from config.config_snapshot import ConfigSnapshotManager, ConfigSourceSignature
    from fastapi import FastAPI
    from fastapi.testclient import TestClient
    from ontology import view_cache as ontology_view_cache_module
    from ontology.view_cache import OntologyViewCache
    from workspace import workspaces as workspaces_module
    from workspace.catalog_snapshot import (
        WorkspaceCatalogData,
        WorkspaceCatalogManager,
        WorkspaceFileSignature,
        WorkspaceSourceSignature,
    )


    config_now = [0.0]
    config_signature = ConfigSourceSignature(exists=False)
    config_signature_error = [False]

    def config_signature_loader(_path):
        if config_signature_error[0]:
            raise OSError("synthetic transient signature error")
        return config_signature

    config_manager = ConfigSnapshotManager(
        source_path="synthetic-config.json",
        loader=lambda _environment: {"storage": {"root": "synthetic"}},
        environment={},
        clock=lambda: config_now[0],
        signature_loader=config_signature_loader,
        is_transient_error=lambda exc: isinstance(exc, OSError),
    )
    config_error_manager = ConfigSnapshotManager(
        source_path="synthetic-error.json",
        loader=lambda _environment: (_ for _ in ()).throw(RuntimeError("synthetic config load error")),
        environment={},
        signature_loader=lambda _path: config_signature,
    )

    workspace_now = [0.0]
    missing_file = WorkspaceFileSignature(exists=False)
    workspace_signature = WorkspaceSourceSignature(
        runtime_root="synthetic-runtime",
        settings=missing_file,
        workspaces_root=missing_file,
        metadata=(),
    )
    workspace_signature_error = [False]

    def workspace_signature_loader():
        if workspace_signature_error[0]:
            raise OSError("synthetic transient signature error")
        return workspace_signature

    workspace_data = WorkspaceCatalogData(
        source_signature=workspace_signature,
        default_workspace_id="workspace_demo",
        items=({"id": "workspace_demo", "name": "Demo"},),
    )
    workspace_manager = WorkspaceCatalogManager(
        loader=lambda: workspace_data,
        signature_loader=workspace_signature_loader,
        clock=lambda: workspace_now[0],
        is_transient_error=lambda exc: isinstance(exc, OSError),
    )
    workspace_error_manager = WorkspaceCatalogManager(
        loader=lambda: (_ for _ in ()).throw(RuntimeError("synthetic workspace load error")),
        signature_loader=lambda: workspace_signature,
    )

    ontology_now = [0.0]
    ontology_signature_error = [False]

    def ontology_signature_loader():
        if ontology_signature_error[0]:
            raise OSError("synthetic transient signature error")
        return "tree-v1"

    ontology_cache = OntologyViewCache(
        clock=lambda: ontology_now[0],
        check_interval_seconds=1.5,
    )
    ontology_error_cache = OntologyViewCache()

    monkeypatch.setenv("PERF_CONFIG_SNAPSHOT_ENABLED", "false")
    monkeypatch.setattr(
        system_config_module,
        "_load_system_config_unlocked",
        lambda: {"storage": {"root": "synthetic"}},
    )
    monkeypatch.setenv("PERF_WORKSPACE_SNAPSHOT_ENABLED", "false")
    monkeypatch.setattr(
        workspaces_module,
        "_list_workspaces_authoritative",
        lambda: [],
    )
    monkeypatch.setenv("PERF_ONTOLOGY_VIEW_CACHE_ENABLED", "false")

    app = FastAPI()
    install_http_middleware(app)

    @app.get("/cache-observability")
    async def cache_observability_route():
        config_manager.load()
        config_manager.load()
        config_now[0] = 2.0
        config_signature_error[0] = True
        config_manager.load()
        with pytest.raises(RuntimeError):
            config_error_manager.load()
        system_config_module.load_system_config()

        workspace_manager.get_snapshot()
        workspace_manager.get_snapshot()
        workspace_now[0] = 2.0
        workspace_signature_error[0] = True
        workspace_manager.get_snapshot()
        with pytest.raises(RuntimeError):
            workspace_error_manager.get_snapshot()
        workspaces_module.list_workspaces()

        def load_tree():
            return [{"name": "synthetic.txt", "type": "file"}]

        ontology_cache.get_package_tree(
            workspace_id="workspace_demo",
            ontology_id="ontology_demo",
            version="v1",
            loader=load_tree,
            signature_loader=ontology_signature_loader,
        )
        ontology_cache.get_package_tree(
            workspace_id="workspace_demo",
            ontology_id="ontology_demo",
            version="v1",
            loader=load_tree,
            signature_loader=ontology_signature_loader,
        )
        ontology_now[0] = 2.0
        ontology_signature_error[0] = True
        ontology_cache.get_package_tree(
            workspace_id="workspace_demo",
            ontology_id="ontology_demo",
            version="v1",
            loader=load_tree,
            signature_loader=ontology_signature_loader,
        )
        with pytest.raises(RuntimeError):
            ontology_error_cache.get_package_tree(
                workspace_id="workspace_demo",
                ontology_id="ontology_error",
                version="v1",
                loader=lambda: (_ for _ in ()).throw(RuntimeError("synthetic ontology load error")),
            )
        ontology_view_cache_module.get_package_tree_cached(
            workspace_id="workspace_demo",
            ontology_id="ontology_bypass",
            version="v1",
            loader=lambda: [],
        )
        return {"ok": True}

    with TestClient(app) as client:
        response = client.get("/cache-observability")

    assert response.status_code == 200
    timing_names = {item.split(";", 1)[0] for item in response.headers["server-timing"].split(", ")}
    assert {"system_config", "workspace_catalog", "ontology_view"} <= timing_names
    outcomes_by_cache = {}
    for record in _snapshot(metrics, "agent.cache.event.count"):
        labels = record["labels"]
        outcomes_by_cache.setdefault(labels["cache_name"], set()).add(labels["result"])
    assert outcomes_by_cache == {
        "system_config": {"bypass", "error", "hit", "miss", "stale"},
        "workspace_catalog": {"bypass", "error", "hit", "miss", "stale"},
        "ontology_view": {"bypass", "error", "hit", "miss", "stale"},
    }


def test_streaming_header_is_pre_start_only_and_late_timing_is_still_metered(metrics):
    from api.middleware import install_http_middleware
    from fastapi import FastAPI
    from fastapi.responses import StreamingResponse
    from fastapi.testclient import TestClient
    from integration.observability import performance

    app = FastAPI()
    install_http_middleware(app)

    @app.get("/stream")
    async def stream_route():
        async def body():
            assert performance.record_timing("system_config", 8) is True
            yield b"ok"

        return StreamingResponse(body())

    with TestClient(app) as client:
        response = client.get("/stream")

    assert response.status_code == 200
    assert response.headers["server-timing"].startswith("request;dur=")
    assert "system_config" not in response.headers["server-timing"]
    phases = {
        record["labels"]["phase_name"]: record["value"]["count"]
        for record in _snapshot(metrics, "agent.request.phase.duration")
    }
    # The whole-request phase is header-only; named phases are metered even after the headers.
    assert phases == {"system_config": 1}
    assert performance.record_timing("system_config", 1) is False


def _http_scope(path: str) -> dict:
    return {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": "GET",
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("ascii"),
        "query_string": b"",
        "headers": [],
        "client": ("127.0.0.1", 12345),
        "server": ("localhost", 80),
    }


async def _empty_receive() -> dict:
    return {"type": "http.request", "body": b"", "more_body": False}


async def _discard_send(_message: dict) -> None:
    return None


def _server_timing_from_messages(messages: list[dict]) -> str:
    start = next(message for message in messages if message["type"] == "http.response.start")
    headers = {key.decode("latin-1").lower(): value.decode("latin-1") for key, value in start["headers"]}
    return headers.get("server-timing", "")
