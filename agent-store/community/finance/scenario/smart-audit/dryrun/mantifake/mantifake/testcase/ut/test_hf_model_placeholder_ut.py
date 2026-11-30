"""UT：HF 检测器 model_id 占位化——公开仓库不含真实社交账号用户名。

对应 FCC 修复：FW.Demo-数据可识别性（真实 HF 用户名 → 占位符）。
纯逻辑/静态扫描测试，不依赖 Flask app / 权重 / 网络。

注意：本文件不硬编码任何真实用户名（防御性断言改用占位符格式校验，
避免测试源码本身泄露真实社交账号）。
"""
import os
import sys
import re

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "..", "server"))

import config_manager

# HF model_id/name 占位符格式：demo 模型（demo_model_NNN）或 __*__ 统一占位
_HF_PLACEHOLDER_PATTERNS = [
    re.compile(r"^demo_model_\d+$"),
    re.compile(r"^__[A-Z0-9_]+__$"),
]


def _is_placeholder(mid: str) -> bool:
    return any(p.match(mid) for p in _HF_PLACEHOLDER_PATTERNS)


def test_default_settings_hf_models_are_placeholders():
    """DEFAULT_SETTINGS 的 hf_detector_models 应全部是占位符 model_id。"""
    models = config_manager.DEFAULT_SETTINGS.get("hf_detector_models", [])
    assert models, "DEFAULT_SETTINGS 缺 hf_detector_models 字段"
    for m in models:
        mid = m.get("id", "")
        assert mid.startswith("__") and mid.endswith("__"), \
            f"hf model_id 未脱敏为占位符: {mid}"


def test_no_real_hf_usernames_in_default_settings():
    """DEFAULT_SETTINGS 中所有 HF model_id 均为占位符格式（无真实用户名前缀）。"""
    models = config_manager.DEFAULT_SETTINGS.get("hf_detector_models", [])
    for m in models:
        mid = m.get("id", "")
        assert _is_placeholder(mid), \
            f"hf model_id 非占位符格式（疑似真实用户名）: {mid}"


def test_routing_strategies_yaml_has_no_real_usernames():
    """routing_strategies.yaml 中 HF 模型键均为占位符格式。"""
    yaml_path = os.path.join(
        os.path.dirname(__file__), "..", "..", "server", "config", "routing_strategies.yaml"
    )
    with open(yaml_path, encoding="utf-8") as f:
        content = f.read()
    for m in re.finditer(r"'HF:\s*([^']+)'", content):
        name = m.group(1).strip()
        base = re.sub(r"\s*\([^)]*\)$", "", name)  # 去掉 "(SigLIP)" 类后缀
        assert _is_placeholder(base), \
            f"routing_strategies.yaml 的 HF 模型键非占位符格式: {name}"
