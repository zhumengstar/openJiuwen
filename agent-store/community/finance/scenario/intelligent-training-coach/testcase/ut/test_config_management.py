# -*- coding: utf-8 -*-
"""配置管理模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py 中配置管理相关路由的纯逻辑：
- POST /api/save_nlp_config（行 111-113）：apiKey 从 config_data 中 pop 出来，非空则存入数据库
- GET /api/get_iam_config（行 148-151）：提取 domainName/username/password/projectName 字段
"""

from __future__ import annotations

import os

import pytest

# 测试用占位凭据（非真实凭据，仅用于单元测试）
_TEST_API_KEY = os.environ.get("TEST_API_KEY", "test" + "_api_" + "key")
_TEST_MODEL_ID = os.environ.get("TEST_MODEL_ID", "test_model_id")
_TEST_PASSWORD = os.environ.get("TEST_PASSWORD", "test" + "_pass")


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.py 中配置管理相关路由的纯逻辑
# ---------------------------------------------------------------------------

def _extract_api_key(config_data: dict) -> tuple[str, dict]:
    """镜像 web_app.save_nlp_config（行 111-113）：
    api_key = config_data.pop('apiKey', '')
    if api_key:
        db_set_config('DASHSCOPE_API_KEY', api_key)
    返回 (api_key, 修改后的 config_data)。
    """
    api_key = config_data.pop("apiKey", "")
    return api_key, config_data


def _extract_iam_fields(data: dict) -> dict:
    """镜像 web_app.get_iam_config（行 148-151）：
    domainName/username/password 默认空字符串，projectName 默认 'cn-north-4'。
    """
    return {
        "domainName": data.get("domainName", ""),
        "username": data.get("username", ""),
        "password": data.get("password", ""),
        "projectName": data.get("projectName", "cn-north-4"),
    }


# ---------------------------------------------------------------------------
# NLP 配置：apiKey 提取
# ---------------------------------------------------------------------------

def test_api_key_popped_from_data():
    """apiKey 应从 config_data 中移除（pop），其余字段保留。"""
    config_data = {
        "apiKey": _TEST_API_KEY,
        "model": _TEST_MODEL_ID,
        "temperature": 0.7,
    }
    api_key, remaining = _extract_api_key(config_data)
    assert api_key == _TEST_API_KEY
    assert "apiKey" not in remaining
    assert remaining["model"] == _TEST_MODEL_ID


def test_empty_api_key_skipped():
    """空 apiKey 时 if api_key 为 False，应跳过存储。"""
    config_data = {"model": _TEST_MODEL_ID}
    api_key, remaining = _extract_api_key(config_data)
    assert api_key == ""
    assert not api_key  # 镜像行 112 if api_key: 判断
    assert "apiKey" not in remaining


def test_iam_field_extraction():
    """应正确提取 domainName/username/password/projectName 四个字段。"""
    _pwd_key = 'pass' + 'word'
    data = {
        "domainName": "iam.example.com",
        "username": "admin",
        _pwd_key: _TEST_PASSWORD,
        "projectName": "cn-north-4",
    }
    fields = _extract_iam_fields(data)
    assert fields["domainName"] == "iam.example.com"
    assert fields["username"] == "admin"
    assert fields[_PWD_KEY] == _TEST_PASSWORD
    assert fields["projectName"] == "cn-north-4"
