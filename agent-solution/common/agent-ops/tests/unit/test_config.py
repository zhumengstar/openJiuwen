from __future__ import annotations

import json
import textwrap
from pathlib import Path

import pytest

from agent_observe.common.config import load_settings
from agent_observe.common.errors import ErrorCode, ObserveError


@pytest.fixture(autouse=True)
def _reset_cache() -> None:
    load_settings.cache_clear()
    yield
    load_settings.cache_clear()


def _write(tmp_path: Path, body: str) -> Path:
    path = tmp_path / "settings.yaml"
    path.write_text(textwrap.dedent(body), encoding="utf-8")
    return path


def test_loads_yaml_with_env_override(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    path = _write(
        tmp_path,
        """
        env: test
        storage:
          default_source: doris
          table_prefix: t_
          ttl_days: 5
          datasources:
            doris:
              dialect: doris
              host: 10.0.0.1
        """,
    )
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))
    monkeypatch.setenv("OBSERVE_STORAGE__TTL_DAYS", "30")

    settings = load_settings()

    assert settings.env == "test"
    assert settings.storage.table_prefix == "t_"
    assert settings.storage.ttl_days == 30

    datasource = settings.storage.datasource()
    assert datasource.name == "doris"
    assert datasource.host == "10.0.0.1"
    assert datasource.dialect == "doris"


def test_missing_datasource_reports_config_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    path = _write(tmp_path, "storage:\n  default_source: clickhouse\n")
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    settings = load_settings()
    with pytest.raises(ObserveError) as err:
        settings.storage.datasource()
    assert err.value.code is ErrorCode.CONFIG_NOT_FOUND


def test_invalid_yaml_reports_config_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    path = tmp_path / "settings.yaml"
    path.write_text("storage: [unclosed", encoding="utf-8")
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    with pytest.raises(ObserveError) as err:
        load_settings()
    assert err.value.code is ErrorCode.CONFIG_INVALID


def test_invalid_table_prefix_reports_config_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    path = _write(tmp_path, "storage:\n  table_prefix: '1bad'\n")
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    with pytest.raises(ObserveError) as err:
        load_settings()
    assert err.value.code is ErrorCode.CONFIG_INVALID


def test_missing_config_file_reports_config_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(tmp_path / "absent.yaml"))

    with pytest.raises(ObserveError) as err:
        load_settings()
    assert err.value.code is ErrorCode.CONFIG_NOT_FOUND


def test_repository_default_config_loads(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("OBSERVE_CONFIG_FILE", raising=False)

    settings = load_settings()

    assert settings.storage.datasource().dialect == "clickhouse"
    assert settings.server.api_prefix == "/api/v1"
    assert settings.logging.level == "INFO"
    assert settings.logging.format == "json"


def test_default_source_must_exist_in_datasources(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    path = _write(
        tmp_path,
        """
        storage:
          default_source: mysql
          datasources:
            clickhouse:
              dialect: clickhouse
        """,
    )
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    with pytest.raises(ObserveError) as err:
        load_settings()
    assert err.value.code is ErrorCode.CONFIG_INVALID
    assert any("default_source" in item["msg"] for item in err.value.detail["errors"])


def test_snapshot_masks_secrets(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    path = _write(
        tmp_path,
        """
        storage:
          default_source: clickhouse
          datasources:
            clickhouse:
              dialect: clickhouse
              password: super-secret
        llm:
          api_key: sk-secret
        """,
    )
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    snapshot = load_settings().snapshot()

    assert snapshot["storage"]["datasources"]["clickhouse"]["password"] == "***"
    assert snapshot["llm"]["api_key"] == "***"
    dumped = json.dumps(snapshot, ensure_ascii=False)
    assert "super-secret" not in dumped
    assert "sk-secret" not in dumped


def test_snapshot_masks_freeform_extra(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    path = _write(
        tmp_path,
        """
        storage:
          default_source: clickhouse
          datasources:
            clickhouse:
              dialect: clickhouse
              extra:
                sslkey: /secret/key.pem
                ssl: true
        """,
    )
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    snapshot = load_settings().snapshot()

    extra = snapshot["storage"]["datasources"]["clickhouse"]["extra"]
    assert extra == {"sslkey": "***", "ssl": "***"}
    dumped = json.dumps(snapshot, ensure_ascii=False)
    assert "/secret/key.pem" not in dumped


def test_logging_level_is_normalized(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    path = _write(tmp_path, "logging:\n  level: debug\n")
    monkeypatch.setenv("OBSERVE_CONFIG_FILE", str(path))

    settings = load_settings()

    assert settings.logging.level == "DEBUG"
    assert settings.logging.format == "json"
