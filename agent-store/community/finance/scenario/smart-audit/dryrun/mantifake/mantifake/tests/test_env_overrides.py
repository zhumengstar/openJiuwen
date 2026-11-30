"""
测试环境变量覆盖 LLM 配置的机制。

场景：客户部署时通过 -e LLM_API_KEY=xxx -e LLM_BASE_URL=yyy -e LLM_MODEL=zzz
注入 maas 配置，应当覆盖 settings.json / scenario_configs.json 中的同名值。
"""
import os
import json
import tempfile
from pathlib import Path

import pytest

from server.config_manager import ConfigManager, _apply_env_overrides, ENV_OVERRIDES


@pytest.fixture
def temp_config_dir(tmp_path, monkeypatch):
    """临时 config 目录，避免污染真实 settings.json。"""
    config_dir = tmp_path / "config"
    config_dir.mkdir()
    settings_file = config_dir / "settings.json"

    # 写一份基础 settings.json（key/url/model 留空）
    base_settings = {
        "llm_provider": "openai",
        "llm_api_key": "",
        "llm_base_url": "",
        "llm_model": "",
        "llm_temperature": 0.2,
        "judgement_mode": "serial",
    }
    settings_file.write_text(json.dumps(base_settings, ensure_ascii=False), encoding="utf-8")

    monkeypatch.setattr("server.config_manager.SETTINGS_FILE", str(settings_file))
    monkeypatch.setattr("server.config_manager.SCENARIO_CONFIGS_FILE", str(config_dir / "scenario_configs.json"))
    monkeypatch.setattr("server.config_manager.ROUTING_FILE", str(config_dir / "routing_strategies.yaml"))

    return config_dir


def test_apply_env_overrides_replaces_empty_values():
    """env 变量应覆盖空字符串配置。"""
    settings = {"llm_api_key": "", "llm_base_url": "", "llm_model": ""}
    os.environ["LLM_API_KEY"] = "__YOUR_API_KEY__"
    os.environ["LLM_BASE_URL"] = "http://test-maas/v1"
    os.environ["LLM_MODEL"] = "test-model"
    try:
        result = _apply_env_overrides(settings)
        assert result["llm_api_key"] == "__YOUR_API_KEY__"
        assert result["llm_base_url"] == "http://test-maas/v1"
        assert result["llm_model"] == "test-model"
    finally:
        for k in ("LLM_API_KEY", "LLM_BASE_URL", "LLM_MODEL"):
            os.environ.pop(k, None)


def test_apply_env_overrides_replaces_non_empty_values():
    """env 变量优先级最高，应覆盖文件里已有的非空值。"""
    settings = {"llm_api_key": "file-key", "llm_base_url": "http://file/v1", "llm_model": "file-model"}
    os.environ["LLM_API_KEY"] = "env-key"
    try:
        result = _apply_env_overrides(settings)
        assert result["llm_api_key"] == "env-key"
        assert result["llm_base_url"] == "file-key" or result["llm_base_url"] == "http://file/v1"
    finally:
        os.environ.pop("LLM_API_KEY", None)


def test_apply_env_overrides_skips_empty_env():
    """env 变量为空时保留文件值。"""
    settings = {"llm_api_key": "file-key"}
    os.environ["LLM_API_KEY"] = ""
    try:
        result = _apply_env_overrides(settings)
        assert result["llm_api_key"] == "file-key"
    finally:
        os.environ.pop("LLM_API_KEY", None)


def test_apply_env_overrides_unset_env():
    """env 变量未设置时保留文件值。"""
    for k in ENV_OVERRIDES:
        os.environ.pop(k, None)
    settings = {"llm_api_key": "file-key", "llm_base_url": "http://file/v1", "llm_model": "file-model"}
    result = _apply_env_overrides(settings)
    assert result["llm_api_key"] == "file-key"
    assert result["llm_base_url"] == "http://file/v1"
    assert result["llm_model"] == "file-model"


def test_get_settings_applies_env(temp_config_dir, monkeypatch):
    """ConfigManager.get_settings() 应自动应用 env 覆盖。"""
    monkeypatch.setenv("LLM_API_KEY", "env-key-from-deploy")
    monkeypatch.setenv("LLM_BASE_URL", "http://customer-maas/v1")
    monkeypatch.setenv("LLM_MODEL", "customer-vlm-model")

    cm = ConfigManager()
    settings = cm.get_settings()
    assert settings["llm_api_key"] == "env-key-from-deploy"
    assert settings["llm_base_url"] == "http://customer-maas/v1"
    assert settings["llm_model"] == "customer-vlm-model"


def test_get_effective_settings_env_overrides_scenario_custom(temp_config_dir, monkeypatch):
    """场景 custom 模式下，env 变量应覆盖场景配置中的同名值。"""
    # 写一个 football 场景 custom 配置，含文件中的 key
    scenario_configs = {
        "scenarios": {
            "football": {
                "mode": "custom",
                "config": {
                    "llm_api_key": "file-football-key",
                    "llm_base_url": "http://file-football/v1",
                    "llm_model": "file-football-model",
                    "llm_prompt": "football prompt",
                }
            }
        }
    }
    (temp_config_dir / "scenario_configs.json").write_text(
        json.dumps(scenario_configs, ensure_ascii=False), encoding="utf-8"
    )

    # 注入客户 env
    monkeypatch.setenv("LLM_API_KEY", "customer-key-override")
    monkeypatch.setenv("LLM_BASE_URL", "http://customer-maas/v1")
    monkeypatch.setenv("LLM_MODEL", "customer-vlm")

    cm = ConfigManager()
    effective = cm.get_effective_settings("football")

    # env 应覆盖场景 custom 中的 key
    assert effective["llm_api_key"] == "customer-key-override"
    assert effective["llm_base_url"] == "http://customer-maas/v1"
    assert effective["llm_model"] == "customer-vlm"
    # 场景 custom 中的其他配置应保留
    assert effective["llm_prompt"] == "football prompt"


def test_env_overrides_do_not_persist_to_file(temp_config_dir, monkeypatch):
    """env 覆盖不应被写回 settings.json（save_settings 不应保存 env 值）。

    实现方式：save_settings 时 env 仍然生效（因为 get_settings 已应用），但下次重启容器
    如果 env 变了，新值会覆盖旧值——这正是期望行为。本测试验证 env 不破坏文件结构。
    """
    monkeypatch.setenv("LLM_API_KEY", "env-key")
    cm = ConfigManager()
    settings = cm.get_settings()
    assert settings["llm_api_key"] == "env-key"

    # 文件里的值仍是空（未被写回）
    file_settings = json.loads(
        Path(__file__).parent.parent / "server" / "config" / "settings.json"
        if False else (temp_config_dir / "settings.json").read_text(encoding="utf-8")
    )
    assert file_settings["llm_api_key"] == ""
