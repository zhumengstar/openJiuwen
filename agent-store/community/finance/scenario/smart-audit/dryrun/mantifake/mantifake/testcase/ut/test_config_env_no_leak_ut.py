"""UT：config_manager 环境变量注入不泄漏到 settings.json。

对应 FCC 修复：config_manager env leak（env-injected LLM_API_KEY 不应持久化到磁盘）。
纯逻辑测试，不依赖 Flask app / 权重。
"""
import os
import sys
import json
import tempfile
import shutil

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "..", "server"))

import config_manager


def _fresh_cm(tmp):
    config_manager.SETTINGS_FILE = os.path.join(tmp, "settings.json")
    config_manager.SCENARIO_CONFIGS_FILE = os.path.join(tmp, "scenario_configs.json")
    config_manager.CONFIG_DIR = tmp
    os.makedirs(tmp, exist_ok=True)
    return config_manager.ConfigManager()


def test_env_injected_key_stays_in_memory_not_file(monkeypatch):
    """环境变量 LLM_API_KEY 注入后：内存可见，但 save_settings 不写入磁盘文件。"""
    tmp = tempfile.mkdtemp()
    try:
        monkeypatch.setenv("LLM_API_KEY", "SECRET_FROM_ENV_UT_12345")
        cm = _fresh_cm(tmp)
        # 内存 settings 应含 env 注入的 key
        s = cm.get_settings()
        assert s.get("llm_api_key") == "SECRET_FROM_ENV_UT_12345", "env key 未注入到内存"

        # 触发一次 save_settings（模拟前端保存其它字段）
        cm.save_settings({"llm_model": "gpt-4o-mini"})

        # 磁盘 settings.json 不应含真实 env key
        with open(config_manager.SETTINGS_FILE, encoding="utf-8") as f:
            on_disk = json.load(f)
        assert on_disk.get("llm_api_key") != "SECRET_FROM_ENV_UT_12345", \
            "env key 泄漏到 settings.json 磁盘文件"
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def test_raw_settings_unaffected_by_env(monkeypatch):
    """_raw_settings 不应被 env 覆盖污染。"""
    tmp = tempfile.mkdtemp()
    try:
        monkeypatch.setenv("LLM_API_KEY", "ENV_ONLY_VALUE")
        cm = _fresh_cm(tmp)
        raw = cm.raw_settings if isinstance(cm.raw_settings, dict) else {}
        assert raw.get("llm_api_key") != "ENV_ONLY_VALUE", \
            "_raw_settings 被 env 污染，save_settings 会把 env key 落盘"
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
