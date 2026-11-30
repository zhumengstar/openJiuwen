# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Process-wide local observability configuration tests."""

from __future__ import annotations

import pytest
from integration.observability.config import (
    DEFAULT_CONFIG,
    ENV_VARS,
    GIB,
    INTERNAL_FIELDS,
    UI_FIELDS,
    ObservabilityConfigError,
    config_from_env,
    merge_config,
)


def test_defaults_match_the_design():
    assert DEFAULT_CONFIG.enabled is True
    assert DEFAULT_CONFIG.retention_days == 30
    assert DEFAULT_CONFIG.max_storage_bytes == 2 * GIB
    assert DEFAULT_CONFIG.queue_max_events == 10000
    assert DEFAULT_CONFIG.metrics_snapshot_interval_s == 60


def test_ui_values_expose_only_the_three_ui_fields():
    assert DEFAULT_CONFIG.ui_values() == {"enabled": True, "retention_days": 30, "max_storage_bytes": 2 * GIB}
    assert set(UI_FIELDS) | set(INTERNAL_FIELDS) == set(ENV_VARS)


def test_merge_config_coerces_and_keeps_other_fields():
    config = merge_config({"enabled": "off", "retention_days": "7"})

    assert config.enabled is False
    assert config.retention_days == 7
    assert config.max_storage_bytes == DEFAULT_CONFIG.max_storage_bytes


@pytest.mark.parametrize(
    "values",
    [
        {"scan_days": 7},
        {"metrics_enabled": False},
        {"retention_days": 0},
        {"retention_days": 2.5},
        {"retention_days": True},
        {"retention_days": float("inf")},
        {"max_storage_bytes": 0},
        {"enabled": "maybe"},
    ],
)
def test_merge_config_rejects_unknown_or_invalid_values(values):
    with pytest.raises(ObservabilityConfigError):
        merge_config(values)


def test_ui_updates_cannot_change_internal_fields():
    with pytest.raises(ObservabilityConfigError):
        merge_config({"queue_max_events": 5}, allowed_fields=UI_FIELDS)


def test_config_from_env_reads_initial_values_and_skips_blank_ones():
    config = config_from_env(
        {
            ENV_VARS["enabled"]: "false",
            ENV_VARS["queue_max_events"]: "500",
            ENV_VARS["retention_days"]: "  ",
        }
    )

    assert config.enabled is False
    assert config.queue_max_events == 500
    assert config.retention_days == DEFAULT_CONFIG.retention_days


@pytest.fixture
def config_store(monkeypatch, tmp_path):
    """A fresh process-level config store rooted in this test's runtime."""
    from integration.observability import config as config_module

    monkeypatch.setenv("PROJECT_ROOT", str(tmp_path / "runtime-root"))
    monkeypatch.setattr(config_module, "_current", None)
    monkeypatch.setattr(config_module, "_listeners", [])
    return config_module


def test_saved_ui_fields_persist_and_override_environment(config_store, monkeypatch, tmp_path):
    monkeypatch.setenv("OBSERVABILITY_RETENTION_DAYS", "14")
    monkeypatch.setenv("OBSERVABILITY_QUEUE_MAX_EVENTS", "500")
    assert config_store.current_config().retention_days == 14

    config_store.save_config({"enabled": False, "max_storage_bytes": GIB})
    config_store.reset_config_cache()
    reloaded = config_store.current_config()

    saved_path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    assert saved_path.is_file()
    assert (reloaded.enabled, reloaded.retention_days, reloaded.max_storage_bytes) == (False, 14, GIB)
    assert reloaded.queue_max_events == 500


def test_saving_rewrites_a_hand_edited_invalid_value_with_the_effective_one(config_store, tmp_path):
    import json

    saved_path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    saved_path.parent.mkdir(parents=True)
    saved_path.write_text(json.dumps({"retention_days": 0}), encoding="utf-8")
    config_store.reset_config_cache()

    config_store.save_config({"enabled": False})
    config_store.reset_config_cache()

    assert json.loads(saved_path.read_text(encoding="utf-8")) == {"enabled": False, "retention_days": 30}
    assert config_store.current_config().enabled is False


def test_fields_never_saved_keep_following_their_environment_variable(config_store, monkeypatch, tmp_path):
    import json
    import logging

    config_store.save_config({"enabled": False})
    saved_path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    assert json.loads(saved_path.read_text(encoding="utf-8")) == {"enabled": False}

    monkeypatch.setenv("OBSERVABILITY_RETENTION_DAYS", "9")
    monkeypatch.setenv("OBSERVABILITY_ENABLED", "true")
    monkeypatch.setattr(config_store, "_overridden_reported", set())
    config_store.reset_config_cache()
    with _CapturedWarnings(logging.getLogger("observability.config")) as messages:
        reloaded = config_store.current_config()

    assert (reloaded.enabled, reloaded.retention_days) == (False, 9)
    assert any("OBSERVABILITY_ENABLED is ignored" in message for message in messages)


class _CapturedWarnings:
    def __init__(self, logger):
        self.logger = logger
        self.messages = []
        self.handler = None

    def __enter__(self):
        import logging

        messages = self.messages

        class Collect(logging.Handler):
            def emit(self, record):
                messages.append(record.getMessage())

        self.handler = Collect(level=logging.WARNING)
        self.logger.addHandler(self.handler)
        return self.messages

    def __exit__(self, *exc):
        self.logger.removeHandler(self.handler)


def test_save_notifies_listeners_and_survives_a_failing_one(config_store):
    seen = []

    def failing(_config):
        raise RuntimeError("listener down")

    config_store.add_config_listener(failing)
    config_store.add_config_listener(seen.append)
    updated = config_store.save_config({"retention_days": 7})

    assert [config.retention_days for config in seen] == [7]
    assert config_store.current_config() is updated


def test_invalid_updates_are_rejected_without_writing(config_store, tmp_path):
    with pytest.raises(ObservabilityConfigError):
        config_store.save_config({"queue_max_events": 5})
    with pytest.raises(ObservabilityConfigError):
        config_store.save_config({"retention_days": 0})

    assert not (tmp_path / "runtime-root" / "runtime" / "observability" / "config.json").exists()
    assert config_store.current_config().retention_days == DEFAULT_CONFIG.retention_days


def test_unreadable_saved_file_falls_back_to_environment(config_store, tmp_path):
    path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    path.parent.mkdir(parents=True)
    path.write_text('{"retention_days": "many"}', encoding="utf-8")

    assert config_store.current_config() == DEFAULT_CONFIG


def test_nested_reads_while_loading_use_environment_values(config_store, monkeypatch):
    # Resolving the config path reads the system config, which records cache
    # metrics, which read this configuration again on the same thread.
    from integration.observability import paths

    nested = []
    original = paths.config_path

    def reentrant_path():
        nested.append(config_store.current_config())
        return original()

    monkeypatch.setattr(paths, "config_path", reentrant_path)

    assert config_store.current_config() == DEFAULT_CONFIG
    assert nested == [DEFAULT_CONFIG]


def test_invalid_environment_values_fall_back_per_field(config_store, monkeypatch):
    monkeypatch.setenv("OBSERVABILITY_RETENTION_DAYS", "abc")
    monkeypatch.setenv("OBSERVABILITY_MAX_STORAGE_BYTES", "1048576")

    config = config_store.current_config()

    assert (config.retention_days, config.max_storage_bytes) == (DEFAULT_CONFIG.retention_days, 1048576)
    # The admin can still save a fix through the UI.
    assert config_store.save_config({"retention_days": 7}).retention_days == 7


def test_a_failing_load_never_raises(config_store, monkeypatch):
    def broken_path():
        raise OSError("system config unreadable")

    monkeypatch.setattr(config_store, "_config_file", broken_path)

    assert config_store.current_config() == DEFAULT_CONFIG


def test_other_processes_pick_up_a_saved_configuration(config_store, tmp_path):
    import json
    import os

    assert config_store.current_config().enabled is True
    assert config_store.reload_if_changed() is False
    seen = []
    config_store.add_config_listener(seen.append)
    path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"enabled": False}), encoding="utf-8")  # saved by another process
    os.utime(path, ns=(1, 1))

    assert config_store.reload_if_changed() is True
    assert config_store.current_config().enabled is False
    assert [config.enabled for config in seen] == [False]
    assert config_store.reload_if_changed() is False


def test_a_save_keeps_what_another_process_saved_meanwhile(config_store, tmp_path):
    import json

    assert config_store.current_config().retention_days == 30
    path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"retention_days": 7}), encoding="utf-8")  # not reloaded here yet

    saved = config_store.save_config({"enabled": False})

    assert (saved.enabled, saved.retention_days) == (False, 7)
    assert json.loads(path.read_text(encoding="utf-8")) == {"enabled": False, "retention_days": 7}


def test_a_reload_read_before_a_save_does_not_undo_it(config_store, monkeypatch, tmp_path):
    import json
    import os

    assert config_store.current_config().enabled is True
    path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"enabled": False}), encoding="utf-8")
    os.utime(path, ns=(1, 1))
    original = config_store.load_config

    def load_then_race_a_save(path=None):
        loaded = original(path)
        monkeypatch.setattr(config_store, "load_config", original)
        config_store.save_config({"retention_days": 7})  # lands while the reload is between read and store
        return loaded

    monkeypatch.setattr(config_store, "load_config", load_then_race_a_save)

    assert config_store.reload_if_changed() is False
    assert (config_store.current_config().enabled, config_store.current_config().retention_days) == (False, 7)


def test_an_invalid_saved_field_does_not_void_the_other_saved_fields(config_store, tmp_path):
    import json

    path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"enabled": "flase", "retention_days": 90}), encoding="utf-8")

    config = config_store.current_config()

    assert (config.enabled, config.retention_days) == (True, 90)


def test_a_config_file_that_cannot_be_read_now_keeps_the_current_values(config_store, tmp_path):
    import json
    import os

    path = tmp_path / "runtime-root" / "runtime" / "observability" / "config.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"retention_days": 90}), encoding="utf-8")
    assert config_store.current_config().retention_days == 90
    path.write_text('{"retention_days": 9', encoding="utf-8")  # caught half-written by a non-atomic edit
    os.utime(path, ns=(1, 1))

    assert config_store.reload_if_changed() is False
    assert config_store.current_config().retention_days == 90
    path.write_text(json.dumps({"retention_days": 91}), encoding="utf-8")
    os.utime(path, ns=(2, 2))  # an in-place rewrite on a coarse clock may keep the old size and time
    assert config_store.reload_if_changed() is True
    assert config_store.current_config().retention_days == 91
