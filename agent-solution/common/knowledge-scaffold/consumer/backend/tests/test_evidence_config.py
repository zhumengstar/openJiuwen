# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import json

import pytest
from config import system_config
from config.evidence_config import EvidenceConfig


def _use_config_path(monkeypatch, tmp_path):
    path = tmp_path / "system_config.json"
    monkeypatch.setattr(system_config, "CONFIG_PATH", path)
    monkeypatch.setattr(system_config, "CONFIG_DIR", path.parent)
    return path


def test_saved_evidence_config_overrides_environment(monkeypatch, tmp_path):
    path = _use_config_path(monkeypatch, tmp_path)
    monkeypatch.setenv("ONTOLOGY_EVIDENCE_ENABLED", "false")
    monkeypatch.setenv("ONTOLOGY_EVIDENCE_ROLLOUT_MODE", "off")
    path.write_text(
        json.dumps(
            {
                "ontology_evidence": {
                    "enabled": True,
                    "rollout_mode": "allowlist",
                    "rollout_workspace_ids": "workspace-a,workspace-b",
                    "semantic_mode": "off",
                    "auto_ground_business_data": False,
                }
            }
        ),
        encoding="utf-8",
    )

    config = EvidenceConfig.load()

    assert config.enabled is True
    assert config.workspace_mode("workspace-a") == "allowlist"
    assert config.workspace_mode("workspace-c") == "off"
    assert config.semantic_enabled is False
    assert config.auto_ground_business_data is False


def test_auto_ground_business_data_can_be_saved_from_system_config(monkeypatch, tmp_path):
    _use_config_path(monkeypatch, tmp_path)

    saved = system_config.update_system_config_section(
        "ontology_evidence",
        {"auto_ground_business_data": False},
    )

    assert saved["auto_ground_business_data"] is False
    assert EvidenceConfig.load().auto_ground_business_data is False


def test_system_config_exposes_only_executable_evidence_switches(monkeypatch, tmp_path):
    _use_config_path(monkeypatch, tmp_path)
    section = system_config.get_public_system_config()["ontology_evidence"]

    assert section["enabled"] is True
    assert section["auto_build_enabled"] is True
    assert section["semantic_mode"] == "off"
    assert section["auto_ground_business_data"] is True
    assert section["runtime_fact_write_mode"] == "sync"
    assert "epoch_compute_mode" not in section
    assert "perf_guard_enabled" not in section
    assert not any(name.startswith("perf_max_") for name in section)


def test_system_config_rejects_unimplemented_evidence_switches(monkeypatch, tmp_path):
    _use_config_path(monkeypatch, tmp_path)

    with pytest.raises(system_config.SystemConfigValidationError, match="不支持字段"):
        system_config.update_system_config_section(
            "ontology_evidence",
            {"perf_guard_enabled": True},
        )


def test_search_requires_structured_context(monkeypatch, tmp_path):
    _use_config_path(monkeypatch, tmp_path)
    with pytest.raises(system_config.SystemConfigValidationError, match="structured_context_enabled"):
        system_config.build_effective_section_config(
            "ontology_evidence",
            {"search_enabled": True, "structured_context_enabled": False},
        )


def test_shadow_mode_builds_but_never_exposes_search():
    config = EvidenceConfig(
        enabled=True,
        rollout_mode="shadow",
        auto_build_enabled=True,
    )
    assert config.builds_indexes("workspace-a") is True
    assert config.exposes_search_tool("workspace-a") is False


def test_candidate_catalog_limits_are_clamped_and_saved_values_win(monkeypatch, tmp_path):
    path = _use_config_path(monkeypatch, tmp_path)
    monkeypatch.setenv("ONTOLOGY_EVIDENCE_CANDIDATE_CATALOG_MAX_ENTRIES", "99999")
    path.write_text(
        json.dumps({"ontology_evidence": {"candidate_catalog_enabled": False}}),
        encoding="utf-8",
    )

    config = EvidenceConfig.load()

    assert config.candidate_catalog_enabled is False
    assert config.candidate_catalog_max_entries == 200
    assert config.candidate_catalog_max_resource_subjects == 60


def test_system_config_rejects_a_non_positive_candidate_catalog_limit(monkeypatch, tmp_path):
    _use_config_path(monkeypatch, tmp_path)

    with pytest.raises(system_config.SystemConfigValidationError, match="必须大于等于 1"):
        system_config.build_effective_section_config(
            "ontology_evidence",
            {"candidate_catalog_max_resource_subjects": 0},
        )


def test_candidate_catalog_limits_survive_a_non_numeric_saved_value(monkeypatch, tmp_path):
    path = _use_config_path(monkeypatch, tmp_path)
    path.write_text(
        json.dumps({"ontology_evidence": {"candidate_catalog_max_entries": "many"}}),
        encoding="utf-8",
    )

    assert EvidenceConfig.load().candidate_catalog_max_entries == 40
