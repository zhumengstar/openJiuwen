# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""User-private model configuration and selection coverage."""

from __future__ import annotations

import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest
from backend_synthetic_credentials import ENCRYPTION_KEY, synthetic_secret


def _isolate_config(tmp_path, monkeypatch):
    from config import system_config

    config_dir = tmp_path / "config"
    config_dir.mkdir()
    monkeypatch.setenv("SECRET_ENCRYPTION_KEY", ENCRYPTION_KEY)
    monkeypatch.setattr(system_config, "CONFIG_DIR", config_dir)
    monkeypatch.setattr(system_config, "CONFIG_PATH", config_dir / "system_config.json")
    return config_dir


def _payload(name="Private Model", *, enabled=True):
    return {
        "name": name,
        "provider": "openai_compatible",
        "base_url": "https://model.example.net/v1",
        "model": "synthetic-model",
        "api_key": synthetic_secret("user-model-credential-01"),
        "enabled": enabled,
    }


def test_profile_document_write_removes_temporary_file(tmp_path, monkeypatch):
    config_dir = _isolate_config(tmp_path, monkeypatch)
    from config.user_llm_profiles import create_user_llm_profile

    create_user_llm_profile("operator_a", _payload())

    assert (config_dir / "user_llm_profiles.json").is_file()
    assert list(config_dir.glob(".user_llm_profiles.*.tmp")) == []


def test_profile_document_write_failure_removes_temporary_file(tmp_path, monkeypatch):
    config_dir = _isolate_config(tmp_path, monkeypatch)
    from config import user_llm_profiles
    from config.user_llm_profiles import create_user_llm_profile

    def fail_dump(_document, stream, **_kwargs):
        stream.write("partial synthetic content")
        raise OSError("synthetic serialization failure")

    monkeypatch.setattr(user_llm_profiles.json, "dump", fail_dump)
    with pytest.raises(OSError, match="synthetic serialization failure"):
        create_user_llm_profile("operator_a", _payload())

    assert not Path(config_dir / "user_llm_profiles.json").exists()
    assert list(config_dir.glob(".user_llm_profiles.*.tmp")) == []


def test_profile_document_replace_failure_removes_temporary_file(tmp_path, monkeypatch):
    config_dir = _isolate_config(tmp_path, monkeypatch)
    from config import user_llm_profiles
    from config.user_llm_profiles import create_user_llm_profile

    def fail_replace(_source, _destination):
        raise OSError("synthetic replace failure")

    monkeypatch.setattr(user_llm_profiles.os, "replace", fail_replace)
    with pytest.raises(OSError, match="synthetic replace failure"):
        create_user_llm_profile("operator_a", _payload())

    assert not Path(config_dir / "user_llm_profiles.json").exists()
    assert list(config_dir.glob(".user_llm_profiles.*.tmp")) == []


def test_user_model_crud_encrypts_and_isolates_owners(tmp_path, monkeypatch):
    config_dir = _isolate_config(tmp_path, monkeypatch)
    from config.user_llm_profiles import (
        UserModelProfileForbiddenError,
        create_user_llm_profile,
        delete_user_llm_profile,
        get_public_user_llm_profile,
        list_user_llm_profiles,
        update_user_llm_profile,
    )

    created = create_user_llm_profile("operator_a", _payload())
    model_config_id = created["id"]
    assert model_config_id.startswith("user:user_model_")
    assert created["owner_user_id"] == "operator_a"
    assert created["has_api_key"] is True
    assert "api_key" not in created

    raw_text = (config_dir / "user_llm_profiles.json").read_text(encoding="utf-8")
    assert synthetic_secret("user-model-credential-01") not in raw_text
    raw = json.loads(raw_text)
    assert raw["profiles"][0]["api_key"].startswith("enc:v1:")
    assert raw["profiles"][0]["owner_user_id"] == "operator_a"

    assert list_user_llm_profiles("operator_b") == []
    with pytest.raises(UserModelProfileForbiddenError, match="无权"):
        get_public_user_llm_profile(model_config_id, owner_user_id="operator_b")
    with pytest.raises(UserModelProfileForbiddenError, match="无权"):
        update_user_llm_profile(
            model_config_id,
            owner_user_id="operator_b",
            payload={"name": "Guessed"},
        )
    with pytest.raises(UserModelProfileForbiddenError, match="无权"):
        delete_user_llm_profile(model_config_id, owner_user_id="operator_b")

    updated = update_user_llm_profile(
        model_config_id,
        owner_user_id="operator_a",
        payload={"name": "Updated Private Model"},
    )
    assert updated["name"] == "Updated Private Model"
    delete_user_llm_profile(model_config_id, owner_user_id="operator_a")
    assert list_user_llm_profiles("operator_a") == []


def test_user_models_allow_same_name_and_resolve_by_unique_id(tmp_path, monkeypatch):
    _isolate_config(tmp_path, monkeypatch)
    from config.system_config import resolve_effective_llm_profile_config
    from config.user_llm_profiles import create_user_llm_profile

    first = create_user_llm_profile("operator_a", _payload("Same Name"))
    second = create_user_llm_profile("operator_b", _payload("Same Name"))
    assert first["id"] != second["id"]

    resolved = resolve_effective_llm_profile_config(
        first["id"],
        workspace_id="workspace_demo",
        user_id="operator_a",
        allow_default_fallback=False,
    )
    assert resolved["id"] == first["id"]
    assert resolved["model_profile_ref"] == {
        "scope": "user",
        "id": first["profile_id"],
    }


def test_admin_personal_model_is_not_listed_or_resolved_for_normal_user(
    tmp_path,
    monkeypatch,
):
    _isolate_config(tmp_path, monkeypatch)
    from config.system_config import (
        get_public_llm_profiles,
        resolve_effective_llm_profile_config,
    )
    from config.user_llm_profiles import (
        UserModelProfileForbiddenError,
        create_user_llm_profile,
    )

    monkeypatch.setattr(
        "config.system_config._enabled_workspace_profiles",
        lambda _workspace_id: [],
    )
    monkeypatch.setattr(
        "config.system_config._workspace_default_ref",
        lambda _workspace_id, _role: None,
    )
    admin_model = create_user_llm_profile("admin", _payload("Admin Private"))
    ordinary_profiles = get_public_llm_profiles(
        workspace_id="workspace_demo",
        user_id="operator_a",
    )["profiles"]
    assert admin_model["id"] not in {profile["id"] for profile in ordinary_profiles}
    with pytest.raises(UserModelProfileForbiddenError, match="无权"):
        resolve_effective_llm_profile_config(
            admin_model["id"],
            workspace_id="workspace_demo",
            user_id="operator_a",
            allow_default_fallback=False,
        )


def test_user_model_probe_does_not_load_invalid_global_defaults(
    tmp_path,
    monkeypatch,
):
    _isolate_config(tmp_path, monkeypatch)
    import asyncio
    import config.user_llm_profiles as user_profiles

    async def fake_probe(profile, **kwargs):
        assert profile["model"] == "synthetic-model"
        assert kwargs["section_label"] == "个人模型"
        return {"success": True, "message": "ok", "tested_at": "now"}

    monkeypatch.setattr(user_profiles, "test_llm_profile_connection", fake_probe)
    result = asyncio.run(
        user_profiles.test_user_llm_profile_connection(
            "operator_a",
            _payload(),
        )
    )
    assert result["success"] is True


def test_disabled_user_model_fails_without_default_fallback(tmp_path, monkeypatch):
    _isolate_config(tmp_path, monkeypatch)
    from config.system_config import resolve_effective_llm_profile_config
    from config.user_llm_profiles import (
        UserModelProfileDisabledError,
        create_user_llm_profile,
    )

    created = create_user_llm_profile("operator_a", _payload(enabled=False))
    with pytest.raises(UserModelProfileDisabledError, match="停用"):
        resolve_effective_llm_profile_config(
            created["id"],
            workspace_id="workspace_demo",
            user_id="operator_a",
            allow_default_fallback=False,
        )


def test_model_config_request_alias_is_backward_compatible():
    from agent.runtime.contracts import RunPreflightSnapshot
    from api.routes.workflows import (
        _requested_model_profile_id,
        _resolved_model_config_id,
    )
    from config.system_config import SystemConfigValidationError

    assert _requested_model_profile_id({}) == ""
    assert _requested_model_profile_id({"model_profile_id": "global:default"}) == "global:default"
    assert _requested_model_profile_id({"model_config_id": "user:private"}) == "user:private"
    assert _requested_model_profile_id(
        {
            "model_config_id": "user:private",
            "model_profile_id": "user:private",
        }
    ) == "user:private"
    with pytest.raises(SystemConfigValidationError, match="same model"):
        _requested_model_profile_id(
            {
                "model_config_id": "user:first",
                "model_profile_id": "user:second",
            }
        )
    for field_name in ("model_config_id", "model_profile_id"):
        for invalid_value in ({"id": "user:private"}, ["user:private"], 17, True):
            with pytest.raises(
                SystemConfigValidationError,
                match="{} must be a string or null".format(field_name),
            ):
                _requested_model_profile_id({field_name: invalid_value})

    snapshot = RunPreflightSnapshot(
        workspace_id="workspace_demo",
        workspace_config_generation=1,
        system_config_generation=1,
        ontology_id="",
        ontology_version="",
        mutation_revision=1,
        model_profile={"id": "global:frozen-default"},
    )
    assert _resolved_model_config_id(snapshot, "") == "global:frozen-default"


def test_execution_record_persists_frozen_model_config_id(tmp_path):
    from persistence.execution_store import ExecutionStore

    store = ExecutionStore(str(tmp_path / "executions"))
    turn, created = store.create_turn_for_run(
        session_id="evaluation-session-atomic",
        user_request="Evaluate synthetic input",
        model_config_id="user:frozen-model",
    )
    assert created is True
    persisted = store.get_turn("evaluation-session-atomic", int(turn["turn_id"]))
    assert persisted is not None
    assert persisted["model_config_id"] == "user:frozen-model"


def test_user_model_audit_fields_include_owner(caplog):
    from agent.runtime.contracts import RunPreflightSnapshot
    from api.routes.workflows import _log_user_model_selection

    snapshot = RunPreflightSnapshot(
        workspace_id="workspace_demo",
        workspace_config_generation=1,
        system_config_generation=1,
        ontology_id="",
        ontology_version="",
        mutation_revision=1,
        model_profile={
            "id": "user:user_model_private",
            "owner_user_id": "operator_a",
        },
    )
    with caplog.at_level("INFO"):
        _log_user_model_selection(
            snapshot,
            requesting_user_id="operator_a",
            session_id="session-audit",
        )
    assert "model_config_id=user:user_model_private" in caplog.text
    assert "owner_user_id=operator_a" in caplog.text
    assert "requesting_user_id=operator_a" in caplog.text


def test_concurrent_private_model_creation_keeps_unique_ids(tmp_path, monkeypatch):
    _isolate_config(tmp_path, monkeypatch)
    from config.user_llm_profiles import create_user_llm_profile

    def create(index):
        return create_user_llm_profile(
            "operator_a",
            {
                **_payload("Concurrent Model"),
                "model": f"synthetic-model-{index}",
            },
        )

    with ThreadPoolExecutor(max_workers=4) as executor:
        created = list(executor.map(create, range(4)))
    assert len({profile["id"] for profile in created}) == 4
