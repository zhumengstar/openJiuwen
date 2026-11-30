# -*- coding: utf-8 -*-
"""Shared pytest fixtures for 智能陪练 e2e regression (HTTP 工具链)."""

from __future__ import annotations

import json
import os
from pathlib import Path

import pytest
import requests

from api_client import base_url, health_check


# ---------------------------------------------------------------------------
# Session-scoped: 服务可达性检查
# ---------------------------------------------------------------------------

@pytest.fixture(scope="session", autouse=True)
def _require_service():
    """E2E 须 Flask 服务已启动。"""
    url = base_url()
    if not health_check():
        pytest.skip("服务不可达 %s，跳过 e2e" % url)


# ---------------------------------------------------------------------------
# 输入数据加载
# ---------------------------------------------------------------------------

@pytest.fixture
def input_data():
    """加载用例目录下的 input.json。"""
    def _load(case_dir: Path) -> dict:
        input_path = case_dir / "input.json"
        if not input_path.is_file():
            pytest.skip("input.json not found in %s" % case_dir)
        return json.loads(input_path.read_text(encoding="utf-8"))
    return _load


@pytest.fixture
def expected_data():
    """加载用例目录下的 expected.json。"""
    def _load(case_dir: Path) -> dict:
        expected_path = case_dir / "expected.json"
        if not expected_path.is_file():
            pytest.skip("expected.json not found in %s" % case_dir)
        return json.loads(expected_path.read_text(encoding="utf-8"))
    return _load


# ---------------------------------------------------------------------------
# 断言辅助
# ---------------------------------------------------------------------------

def _require(condition: bool, message: str = "") -> None:
    if not condition:
        raise AssertionError(message)


def assert_status_code(result: dict, expected: dict) -> None:
    """检查 HTTP 状态码。"""
    exp_code = expected.get("status_code")
    if exp_code is not None:
        got_code = result.get("status_code")
        _require(
            got_code == exp_code,
            "status_code: got %r expected %r" % (got_code, exp_code),
        )


def assert_fields(result: dict, expected: dict) -> None:
    """逐字段检查响应 JSON 中的期望值。"""
    exp_fields = expected.get("fields")
    if not exp_fields:
        return
    got_json = result.get("json") or {}
    for key, exp_val in exp_fields.items():
        _require(key in got_json, "响应缺少字段 %s（got=%r）" % (key, got_json))
        got_val = got_json[key]
        if isinstance(exp_val, str) and isinstance(got_val, str):
            _require(
                got_val == exp_val,
                "fields.%s: got %r expected %r" % (key, got_val, exp_val),
            )
        else:
            _require(
                got_val == exp_val,
                "fields.%s: got %r expected %r" % (key, got_val, exp_val),
            )


def assert_success(result: dict, expected: dict) -> None:
    """检查 success 标志。"""
    exp_success = expected.get("success")
    if exp_success is not None:
        got_json = result.get("json") or {}
        _require(
            got_json.get("success") == exp_success,
            "success: got %r expected %r" % (got_json.get("success"), exp_success),
        )


def assert_response(result: dict, expected: dict) -> None:
    """综合断言：状态码 + success + 字段。"""
    assert_status_code(result, expected)
    assert_success(result, expected)
    assert_fields(result, expected)


def assert_stream(result: dict, expected: dict) -> None:
    """断言流式响应。"""
    _require(result.get("done") is True, "流式未完成 done=%r" % result.get("done"))
    exp_chunks = expected.get("chunks_contain") or []
    full_text = result.get("full_text", "")
    for fragment in exp_chunks:
        _require(
            fragment in full_text,
            "流式响应缺少片段 %r（full_text=%r）" % (fragment, full_text[:200]),
        )


@pytest.fixture
def assert_response_fn():
    return assert_response


@pytest.fixture
def assert_stream_fn():
    return assert_stream


@pytest.fixture
def case_dir(request):
    """当前用例所在目录。"""
    return Path(request.node.fspath).parent
