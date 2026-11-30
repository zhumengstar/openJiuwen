# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""HTTP contracts for user-owned model configurations."""

from __future__ import annotations

from api.auth.auth import AuthUser, require_authenticated_user
from api.dependencies import require_workspace_id
from api.routes import workflows as workflows_module
from api.testing import TestApplication
from backend_synthetic_credentials import ENCRYPTION_KEY, synthetic_secret
from fastapi.testclient import TestClient


def _client(tmp_path, monkeypatch):
    from config import system_config

    config_dir = tmp_path / "config"
    config_dir.mkdir()
    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    monkeypatch.setattr(system_config, "CONFIG_DIR", config_dir)
    monkeypatch.setattr(system_config, "CONFIG_PATH", config_dir / "system_config.json")

    app = TestApplication()
    current = [AuthUser(username="operator_a", role="user")]

    async def user_override():
        return current[0]

    async def workspace_override():
        return "workspace_demo"

    app.dependency_overrides[require_authenticated_user] = user_override
    app.dependency_overrides[require_workspace_id] = workspace_override
    app.include_router(workflows_module.workflows_router)
    return TestClient(app), current


def _payload():
    return {
        "name": "Synthetic Private Model",
        "provider": "openai_compatible",
        "base_url": "https://model.example.net/v1",
        "model": "synthetic-model",
        "api_key": synthetic_secret("user-model-route-credential-01"),
        "enabled": True,
        "owner_user_id": "forged_owner",
    }


def test_user_model_config_routes_crud_and_hide_credentials(tmp_path, monkeypatch):
    client, _current = _client(tmp_path, monkeypatch)

    created = client.post("/agentic/model-configs", json=_payload())
    assert created.status_code == 201
    model_config = created.json()
    assert model_config["owner_user_id"] == "operator_a"
    assert model_config["id"].startswith("user:")
    assert "api_key" not in model_config

    listed = client.get("/agentic/model-configs")
    assert listed.status_code == 200
    assert listed.json()["model_configs"] == [model_config]

    detail = client.get("/agentic/model-configs/{}".format(model_config["id"]))
    assert detail.status_code == 200
    assert "api_key" not in detail.json()

    updated = client.patch(
        "/agentic/model-configs/{}".format(model_config["id"]),
        json={"name": "Updated Synthetic Model", "owner_user_id": "forged_owner"},
    )
    assert updated.status_code == 200
    assert updated.json()["name"] == "Updated Synthetic Model"
    assert updated.json()["owner_user_id"] == "operator_a"

    deleted = client.delete("/agentic/model-configs/{}".format(model_config["id"]))
    assert deleted.status_code == 204
    assert deleted.content == b""
    assert client.get("/agentic/model-configs").json() == {"model_configs": []}


def test_user_model_config_routes_reject_cross_user_access(tmp_path, monkeypatch):
    client, current = _client(tmp_path, monkeypatch)
    model_config_id = client.post("/agentic/model-configs", json=_payload()).json()["id"]

    current[0] = AuthUser(username="operator_b", role="user")
    assert client.get("/agentic/model-configs").json() == {"model_configs": []}
    for method, kwargs in (
        (client.get, {}),
        (client.patch, {"json": {"name": "Guessed"}}),
        (client.delete, {}),
    ):
        response = method(f"/agentic/model-configs/{model_config_id}", **kwargs)
        assert response.status_code == 403
        payload = response.json()
        assert payload["error"]["error_code"] == "MODEL_CONFIG_FORBIDDEN"
        assert "Synthetic Private Model" not in response.text


def test_user_model_config_test_uses_authenticated_owner(tmp_path, monkeypatch):
    client, _current = _client(tmp_path, monkeypatch)
    calls = []

    async def fake_test(owner_user_id, payload, *, run_sync):
        calls.append((owner_user_id, payload, callable(run_sync)))
        return {
            "success": True,
            "message": "connection ok",
            "tested_at": "2026-10-29T00:00:00+00:00",
        }

    monkeypatch.setattr(
        workflows_module,
        "test_user_llm_profile_connection",
        fake_test,
    )
    response = client.post(
        "/agentic/model-configs/test",
        json={
            "name": "Draft Model",
            "base_url": "https://model.example.net/v1",
            "model": "synthetic-model",
            "owner_user_id": "forged_owner",
        },
    )
    assert response.status_code == 200
    assert response.json()["success"] is True
    assert calls[0][0] == "operator_a"
    assert calls[0][1]["owner_user_id"] == "forged_owner"
    assert calls[0][2] is True


def test_normal_user_cannot_test_admin_personal_model(tmp_path, monkeypatch):
    client, current = _client(tmp_path, monkeypatch)
    current[0] = AuthUser(username="admin", role="admin")
    admin_model_id = client.post(
        "/agentic/model-configs",
        json=_payload(),
    ).json()["id"]

    current[0] = AuthUser(username="operator_a", role="user")
    response = client.post(
        "/agentic/model-configs/test",
        json={
            "model_config_id": admin_model_id,
            "name": "Guessed Admin Model",
            "base_url": "https://model.example.net/v1",
            "model": "synthetic-model",
        },
    )
    assert response.status_code == 403
    assert response.json()["error"]["error_code"] == "MODEL_CONFIG_FORBIDDEN"
    assert "Synthetic Private Model" not in response.text
