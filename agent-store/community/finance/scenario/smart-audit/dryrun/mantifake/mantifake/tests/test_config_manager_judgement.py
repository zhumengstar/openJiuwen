"""ConfigManager 新增字段（judgement_mode / serial_thresholds / post_filter 等）测试。"""
import os
import sys
import json
import math
import tempfile
import shutil

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server"))

import config_manager


def _patch_paths(tmpdir):
    """把 ConfigManager 的模块级路径常量重定向到临时目录。"""
    config_manager.SETTINGS_FILE = os.path.join(tmpdir, "settings.json")
    config_manager.SCENARIO_CONFIGS_FILE = os.path.join(tmpdir, "scenario_configs.json")
    config_manager.CONFIG_DIR = tmpdir
    os.makedirs(tmpdir, exist_ok=True)


def _fresh_cm(tmpdir):
    _patch_paths(tmpdir)
    return config_manager.ConfigManager()


def test_default_settings_has_all_new_fields():
    s = config_manager.DEFAULT_SETTINGS
    expected = [
        "paddleocr_crop_enabled",
        "vlm_scope_rules",
        "merge_scope_rules_into_prompt",
        "judgement_mode",
        "tamper_fake_threshold",
        "tamper_strong_evidence_threshold",
        "serial_thresholds",
        "post_filter_enabled",
        "post_filter_mean_threshold",
        "post_filter_max_threshold",
    ]
    for k in expected:
        assert k in s, f"DEFAULT_SETTINGS missing {k}"
    assert s["judgement_mode"] == "parallel"
    assert s["paddleocr_crop_enabled"] is True
    assert s["post_filter_enabled"] is True
    assert s["serial_thresholds"]["all"] == {"fake": 0.6, "real": 0.3}


def test_save_load_new_fields():
    tmp = tempfile.mkdtemp()
    try:
        cm = _fresh_cm(tmp)
        s = cm.get_settings()
        s["judgement_mode"] = "serial"
        s["post_filter_mean_threshold"] = 0.55
        s["serial_thresholds"] = {
            "all": {"fake": 0.7, "real": 0.2},
            "aide": {"fake": 0.6, "real": 0.3},
            "doctamper": {"fake": 0.55, "real": 0.25},
        }
        cm.save_settings(s)

        cm2 = _fresh_cm(tmp)
        s2 = cm2.get_settings()
        assert s2["judgement_mode"] == "serial"
        assert math.isclose(s2["post_filter_mean_threshold"], 0.55)
        assert math.isclose(s2["serial_thresholds"]["all"]["fake"], 0.7)
    finally:
        shutil.rmtree(tmp)


def test_scenario_override_judgement_mode():
    tmp = tempfile.mkdtemp()
    try:
        cm = _fresh_cm(tmp)
        cm.set_scenario_config("football", mode="custom",
                               config={"judgement_mode": "serial"})
        eff = cm.get_effective_settings("football")
        assert eff["judgement_mode"] == "serial"
        # 未覆盖的字段仍用主设置
        assert eff["paddleocr_crop_enabled"] == config_manager.DEFAULT_SETTINGS["paddleocr_crop_enabled"]
    finally:
        shutil.rmtree(tmp)


def test_scenario_inherit_ignores_config():
    tmp = tempfile.mkdtemp()
    try:
        cm = _fresh_cm(tmp)
        cm.set_scenario_config("football", mode="custom",
                               config={"judgement_mode": "serial"})
        cm.set_scenario_config("football", mode="inherit", config={})
        eff = cm.get_effective_settings("football")
        assert eff["judgement_mode"] == "parallel"
    finally:
        shutil.rmtree(tmp)


def test_serial_thresholds_validation():
    tmp = tempfile.mkdtemp()
    try:
        cm = _fresh_cm(tmp)
        s = cm.get_settings()

        bad1 = {"all": {"fake": 0.6, "real": 0.3}, "aide": {"fake": 0.6, "real": 0.3}}
        s["serial_thresholds"] = bad1
        try:
            cm.save_settings(s)
            assert False, "缺少 doctamper 应抛错"
        except ValueError:
            pass

        bad2 = {
            "all": {"fake": 1.5, "real": 0.3},
            "aide": {"fake": 0.6, "real": 0.3},
            "doctamper": {"fake": 0.55, "real": 0.25},
        }
        s2 = cm.get_settings()
        s2["serial_thresholds"] = bad2
        try:
            cm.save_settings(s2)
            assert False, "fake > 1 应抛错"
        except ValueError:
            pass
    finally:
        shutil.rmtree(tmp)


def test_old_settings_json_upgraded():
    tmp = tempfile.mkdtemp()
    try:
        old = {
            "llm_provider": "openai",
            "llm_base_url": "__YOUR_BASE_URL__",
            "llm_api_key": "__YOUR_API_KEY__",
            "llm_model": "gpt-4o-mini",
        }
        os.makedirs(tmp, exist_ok=True)
        with open(os.path.join(tmp, "settings.json"), "w") as f:
            json.dump(old, f)

        _patch_paths(tmp)
        cm = config_manager.ConfigManager()
        s = cm.get_settings()
        assert s["judgement_mode"] == "parallel"
        assert s["paddleocr_crop_enabled"] is True
        assert "serial_thresholds" in s
        assert s["serial_thresholds"]["all"] == {"fake": 0.6, "real": 0.3}
    finally:
        shutil.rmtree(tmp)


def test_mvss_adapter_reads_settings_dict():
    """MVSSAdapter 应通过构造函数接收 settings dict，不直接读盘 settings.json。

    用 ast 解析源码，避免依赖 torch。
    """
    import ast
    mvss_path = os.path.join(
        os.path.dirname(__file__), "..", "server", "adapters", "mvss_adapter.py"
    )
    with open(mvss_path, "r", encoding="utf-8") as f:
        src = f.read()

    # 源码不应有 open('settings.json') 或 json.load 读盘操作
    import re
    read_patterns = [
        r"open\s*\([^)]*settings\.json",
        r"json\.load[^)]*settings\.json",
    ]
    for pat in read_patterns:
        assert not re.search(pat, src), f"MVSSAdapter 不应直接读盘 settings.json: {pat}"

    # __init__ 应包含 settings 参数
    tree = ast.parse(src)
    init_args = []
    for node in ast.walk(tree):
        if isinstance(node, ast.FunctionDef) and node.name == "__init__":
            init_args = [a.arg for a in node.args.args]
            break
    assert "settings" in init_args, "MVSSAdapter.__init__ 应接收 settings 参数"
