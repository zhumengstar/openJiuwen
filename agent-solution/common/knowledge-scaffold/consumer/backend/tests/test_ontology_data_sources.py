# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tests for ontology-scoped business data source storage."""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest
from api.auth.auth import AuthManager
from api.testing import TestApplication
from backend_synthetic_credentials import (
    API_KEY,
    AUTH_SIGNING_SECRET,
    BOOTSTRAP_ADMIN_PASSWORD,
    ENCRYPTION_KEY,
    STRONG_PASSWORD,
    STRONG_PASSWORD_2,
    STRONG_PASSWORD_3,
)
from fastapi.testclient import TestClient
from workspace.workspaces import create_workspace, get_workspace_paths, update_workspace, workspace_scope


def _create_workspace_with_ontology(
    tmp_path,
    monkeypatch,
    *,
    ontology_id: str = "demo-ontology",
    owner=None,
    members=None,
):
    runtime_root = tmp_path / ".onto-runtime"
    monkeypatch.setenv("PROJECT_ROOT", str(runtime_root))
    paths = get_workspace_paths("demo")
    create_workspace("Demo Workspace", workspace_id="demo", set_as_default=True, owner=owner)
    if members is not None:
        update_workspace("demo", members=members)
    _create_ontology(paths, ontology_id)
    return paths


def _create_ontology(paths, ontology_id: str) -> None:
    ontology_dir = paths.ontologies_dir / ontology_id
    ontology_dir.mkdir(parents=True)
    (ontology_dir / "manifest.yaml").write_text(
        "\n".join(
            [
                "kind: ontology-package",
                "schema_version: 0.1",
                f"id: {ontology_id}",
                f"name: {ontology_id}",
                "description: ontology for data source storage",
                "version: 1.0.0",
                "language: zh-CN",
                "",
            ]
        ),
        encoding="utf-8",
    )


def _build_test_client(
    tmp_path,
    monkeypatch,
    *,
    username="admin",
    role="admin",
    workspace_owner=None,
    workspace_members=None,
):
    from api.routes.business_data import business_data_router
    from api.routes.ontologies import ontologies_router

    _create_workspace_with_ontology(
        tmp_path,
        monkeypatch,
        owner=workspace_owner,
        members=workspace_members,
    )
    app = TestApplication()
    app.state.services["TESTING"] = True

    class _DirectIO:
        async def run(self, function, *args, **kwargs):
            return function(*args, **kwargs)

    app.state.agent_execution_runtime = SimpleNamespace(
        short_io=_DirectIO(),
        http_client=object(),
    )
    auth_manager = AuthManager(str(tmp_path / "users.json"), AUTH_SIGNING_SECRET)
    if username == "admin":
        user = auth_manager.authenticate("admin", BOOTSTRAP_ADMIN_PASSWORD)
        assert user is not None
        user = auth_manager.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, STRONG_PASSWORD)
    else:
        auth_manager.create_user(username, STRONG_PASSWORD_2, role=role)
        user = auth_manager.change_password(username, STRONG_PASSWORD_2, STRONG_PASSWORD_3)
    app.state.services["AUTH_MANAGER"] = auth_manager
    app.include_router(business_data_router)
    app.include_router(ontologies_router)
    return TestClient(app), {"Authorization": "Bearer {}".format(auth_manager.issue_token(user))}


def test_ontology_data_source_encrypts_and_publicizes_secret_fields(tmp_path, monkeypatch):
    from agent.tools.business_data.ontology_sources_store import (
        get_ontology_data_source,
        publicize_ontology_data_source,
        set_ontology_data_source,
    )

    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    paths = _create_workspace_with_ontology(tmp_path, monkeypatch)
    with workspace_scope("demo"):
        source = set_ontology_data_source(
            ontology_id="demo-ontology",
            workspace_id="demo",
            data={
                "mode": "direct_provider",
                "provider": "dataagent",
                "config": {
                    "url": "https://dataagent.example.com/",
                    "token": API_KEY,
                    "timeout_seconds": 120,
                },
            },
        )

    raw_text = (paths.workspace_dir / "ontology-data-sources.json").read_text(encoding="utf-8")
    raw = json.loads(raw_text)
    assert raw["version"] == 2
    assert raw["sources"]["demo-ontology"]["mode"] == "direct_provider"
    assert API_KEY not in raw_text
    assert raw["sources"]["demo-ontology"]["config"]["token"].startswith("enc:v1:")

    stored = get_ontology_data_source("demo-ontology", workspace_id="demo")
    assert stored is not None
    assert stored.provider == "dataagent"
    assert stored.config["url"] == "https://dataagent.example.com"
    assert stored.config["token"] == API_KEY
    assert stored.config["timeout_seconds"] == 120

    public = publicize_ontology_data_source(source)
    assert public["mode"] == "direct_provider"
    assert public["provider"] == "dataagent"
    assert public["config"]["has_token"] is True
    assert "token" not in public["config"]

    (paths.workspace_dir / "ontology-bindings.json").write_text("{damaged-after-marker", encoding="utf-8")
    assert get_ontology_data_source("demo-ontology", workspace_id="demo").provider == "dataagent"


def test_binding_summary_does_not_decrypt_provider_secrets(tmp_path, monkeypatch):
    from cryptography.exceptions import InvalidTag

    from agent.tools.business_data import ontology_sources_store as store

    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    _create_workspace_with_ontology(tmp_path, monkeypatch)
    with workspace_scope("demo"):
        store.set_ontology_data_source(
            ontology_id="demo-ontology",
            workspace_id="demo",
            data={
                "mode": "direct_provider",
                "provider": "dataagent",
                "config": {
                    "url": "https://dataagent.example.com/",
                    "token": API_KEY,
                },
            },
        )

    def fail_decryption(*_args, **_kwargs):
        raise InvalidTag

    monkeypatch.setattr(store, "decrypt_provider_config", fail_decryption)
    assert store.get_ontology_data_source_binding_summary(
        "demo-ontology",
        workspace_id="demo",
    ) == {
        "mode": "direct_provider",
        "provider": "dataagent",
    }
    with pytest.raises(InvalidTag):
        store.get_ontology_data_source("demo-ontology", workspace_id="demo")


def test_binding_summary_is_empty_when_data_source_file_is_absent(tmp_path, monkeypatch):
    from agent.tools.business_data.ontology_sources_store import (
        get_ontology_data_source_binding_summary,
    )

    _create_workspace_with_ontology(tmp_path, monkeypatch)
    assert get_ontology_data_source_binding_summary(
        "demo-ontology",
        workspace_id="demo",
    ) == {}


def test_ontology_data_source_update_preserves_existing_secret_when_omitted(tmp_path, monkeypatch):
    from agent.tools.business_data.ontology_sources_store import get_ontology_data_source, set_ontology_data_source

    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    _create_workspace_with_ontology(tmp_path, monkeypatch)
    set_ontology_data_source(
        ontology_id="demo-ontology",
        workspace_id="demo",
        data={
            "mode": "direct_provider",
            "provider": "dataagent",
            "config": {
                "url": "https://old-dataagent.example.com/",
                "token": API_KEY,
                "timeout_seconds": 120,
            },
        },
    )
    updated = set_ontology_data_source(
        ontology_id="demo-ontology",
        workspace_id="demo",
        data={
            "mode": "direct_provider",
            "provider": "dataagent",
            "config": {"url": "https://new-dataagent.example.com/", "timeout_seconds": 30},
        },
    )

    stored = get_ontology_data_source("demo-ontology", workspace_id="demo")
    assert stored is not None
    assert stored.config["url"] == "https://new-dataagent.example.com"
    assert stored.config["token"] == API_KEY
    assert stored.config["timeout_seconds"] == 30
    assert updated.created_at == stored.created_at


def test_ontology_data_source_write_advances_only_workspace_config_generation(
    tmp_path, monkeypatch
):
    from agent.tools.business_data.ontology_sources_store import set_ontology_data_source
    from workspace.workspaces import get_workspace_config_generation

    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    _create_workspace_with_ontology(tmp_path, monkeypatch)
    create_workspace("Other Workspace", workspace_id="other")
    demo_before = get_workspace_config_generation("demo")
    other_before = get_workspace_config_generation("other")

    set_ontology_data_source(
        ontology_id="demo-ontology",
        workspace_id="demo",
        data={
            "mode": "direct_provider",
            "provider": "dataagent",
            "config": {
                "url": "https://dataagent.example.com/",
                "token": API_KEY,
            },
        },
    )

    assert get_workspace_config_generation("demo") == demo_before + 1
    assert get_workspace_config_generation("other") == other_before


def test_failed_ontology_data_source_write_does_not_advance_config_generation(
    tmp_path, monkeypatch
):
    import agent.tools.business_data.ontology_sources_store as source_store
    from workspace.workspaces import get_workspace_config_generation

    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    _create_workspace_with_ontology(tmp_path, monkeypatch)
    before = get_workspace_config_generation("demo")

    def fail_write(*_args, **_kwargs):
        raise OSError("synthetic write failure")

    monkeypatch.setattr(source_store, "_write_json_atomic", fail_write)
    with pytest.raises(OSError, match="synthetic write failure"):
        source_store.set_ontology_data_source(
            ontology_id="demo-ontology",
            workspace_id="demo",
            data={
                "mode": "direct_provider",
                "provider": "dataagent",
                "config": {
                    "url": "https://dataagent.example.com/",
                    "token": API_KEY,
                },
            },
        )

    assert get_workspace_config_generation("demo") == before


def test_connection_ref_writes_are_rejected(tmp_path, monkeypatch):
    from agent.tools.business_data.ontology_sources_store import OntologyDataSourceStoreError, set_ontology_data_source

    _create_workspace_with_ontology(tmp_path, monkeypatch)
    with pytest.raises(OntologyDataSourceStoreError, match="不支持.*connection_ref"):
        set_ontology_data_source(
            ontology_id="demo-ontology",
            workspace_id="demo",
            data={"mode": "connection_ref", "connection_id": "shared"},
        )


@pytest.mark.parametrize(
    ("document", "error_pattern"),
    [
        ({"version": 1, "sources": {}}, "版本不受支持"),
        (
            {
                "version": 2,
                "sources": {
                    "demo-ontology": {
                        "mode": "connection_ref",
                        "connection_id": "shared",
                    }
                },
            },
            "格式无效.*mode 必须为 direct_provider",
        ),
    ],
)
def test_runtime_read_rejects_noncanonical_documents(
    tmp_path,
    monkeypatch,
    document,
    error_pattern,
):
    from agent.tools.business_data.ontology_sources_store import (
        OntologyDataSourceStoreError,
        get_ontology_data_source,
    )

    paths = _create_workspace_with_ontology(tmp_path, monkeypatch)
    (paths.workspace_dir / "ontology-data-sources.json").write_text(
        json.dumps(document),
        encoding="utf-8",
    )

    with pytest.raises(OntologyDataSourceStoreError, match=error_pattern):
        get_ontology_data_source("demo-ontology", workspace_id="demo")


def test_instantiated_channel_mode_is_rejected_until_supported(tmp_path, monkeypatch):
    from agent.tools.business_data.ontology_sources_store import OntologyDataSourceStoreError, set_ontology_data_source

    _create_workspace_with_ontology(tmp_path, monkeypatch)
    with pytest.raises(OntologyDataSourceStoreError, match="instantiated_channel.*尚未启用"):
        set_ontology_data_source(
            ontology_id="demo-ontology",
            workspace_id="demo",
            data={"mode": "instantiated_channel", "database": {"engine": "mysql"}},
        )


def test_delete_ontology_data_source_clears_summary(tmp_path, monkeypatch):
    from agent.tools.business_data.ontology_sources_store import (
        build_ontology_business_data_summary,
        delete_ontology_data_source,
        get_ontology_data_source,
        set_ontology_data_source,
    )

    _create_workspace_with_ontology(tmp_path, monkeypatch)
    set_ontology_data_source(
        ontology_id="demo-ontology",
        workspace_id="demo",
        data={
            "mode": "direct_provider",
            "provider": "dataagent",
            "config": {"url": "https://dataagent.example.com"},
        },
    )
    assert build_ontology_business_data_summary("demo-ontology", workspace_id="demo") == {
        "configured": True,
        "ready": True,
        "mode": "direct_provider",
        "provider": "dataagent",
        "updated_at": get_ontology_data_source("demo-ontology", workspace_id="demo").updated_at,
    }

    assert delete_ontology_data_source("demo-ontology", workspace_id="demo") is True
    assert build_ontology_business_data_summary("demo-ontology", workspace_id="demo") == {
        "configured": False,
        "ready": False,
        "mode": "",
        "provider": "",
        "updated_at": "",
    }


def test_ontology_data_source_routes_manage_private_source(tmp_path, monkeypatch):
    client, headers = _build_test_client(
        tmp_path,
        monkeypatch,
        username="modeler",
        role="user",
        workspace_owner="modeler",
    )
    get_empty = client.get("/agentic/ontologies/demo-ontology/data-source", headers=headers)
    assert get_empty.status_code == 200
    assert get_empty.json() == {"ontology_id": "demo-ontology", "configured": False, "source": None}

    put_response = client.put(
        "/agentic/ontologies/demo-ontology/data-source",
        headers=headers,
        json={
            "mode": "direct_provider",
            "provider": "dataagent",
            "config": {
                "url": "https://dataagent.example.com/",
                "token": API_KEY,
                "timeout_seconds": 120,
            },
        },
    )
    assert put_response.status_code == 200
    payload = put_response.json()
    assert payload["configured"] is True
    assert payload["source"]["provider"] == "dataagent"
    assert payload["source"]["config"]["has_token"] is True
    assert "token" not in payload["source"]["config"]

    delete_response = client.delete("/agentic/ontologies/demo-ontology/data-source", headers=headers)
    assert delete_response.status_code == 200
    assert delete_response.json()["configured"] is False


@pytest.mark.parametrize(
    ("username", "role", "workspace_owner"),
    [
        ("admin", "admin", None),
        ("modeler", "user", "modeler"),
    ],
)
def test_ontology_data_source_test_route_accepts_unsaved_candidate(
    tmp_path,
    monkeypatch,
    username,
    role,
    workspace_owner,
):
    from agent.tools.business_data.resolver import ResolvedBusinessDataSource

    client, headers = _build_test_client(
        tmp_path,
        monkeypatch,
        username=username,
        role=role,
        workspace_owner=workspace_owner,
    )
    captured = {}

    def fake_test_business_data_connection(connection):
        captured["connection"] = connection
        return {
            "success": True,
            "message": "候选配置可用",
            "tested_at": "2026-06-29T10:10:00+00:00",
        }

    monkeypatch.setattr(
        "api.routes.business_data.test_business_data_connection",
        fake_test_business_data_connection,
    )
    response = client.post(
        "/agentic/ontologies/demo-ontology/data-source/test",
        headers=headers,
        json={
            "mode": "direct_provider",
            "provider": "dataagent",
            "config": {"url": "https://candidate.example.com/", "token": API_KEY},
        },
    )
    assert response.status_code == 200
    assert response.json()["message"] == "候选配置可用"
    assert isinstance(captured["connection"], ResolvedBusinessDataSource)
    assert captured["connection"].ontology_id == "demo-ontology"
    assert captured["connection"].provider == "dataagent"
    assert captured["connection"].config["token"] == API_KEY


def test_ontology_data_source_write_routes_reject_workspace_member(tmp_path, monkeypatch):
    client, headers = _build_test_client(
        tmp_path,
        monkeypatch,
        username="modeler",
        role="user",
        workspace_owner="alice",
        workspace_members=["modeler"],
    )
    read_response = client.get(
        "/agentic/ontologies/demo-ontology/data-source",
        headers=headers,
    )
    assert read_response.status_code == 200

    responses = [
        client.put(
            "/agentic/ontologies/demo-ontology/data-source",
            headers=headers,
            json={
                "mode": "direct_provider",
                "provider": "dataagent",
                "config": {"url": "https://candidate.example.com/"},
            },
        ),
        client.delete(
            "/agentic/ontologies/demo-ontology/data-source",
            headers=headers,
        ),
        client.post(
            "/agentic/ontologies/demo-ontology/data-source/test",
            headers=headers,
            json={
                "mode": "direct_provider",
                "provider": "dataagent",
                "config": {"url": "https://candidate.example.com/"},
            },
        ),
    ]
    for response in responses:
        assert response.status_code == 403
        assert response.json() == {
            "error": "Forbidden",
            "code": "WORKSPACE_ACCESS_DENIED",
        }
