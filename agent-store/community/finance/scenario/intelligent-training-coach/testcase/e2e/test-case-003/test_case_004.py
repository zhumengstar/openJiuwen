# -*- coding: utf-8 -*-
"""E2E: 获取聊天记录"""

import json
from pathlib import Path

import pytest

from api_client import api_post, api_get

CASE_DIR = Path(__file__).parent
INPUT_JSON = CASE_DIR / "input.json"
EXPECTED_JSON = CASE_DIR / "expected.json"


def test_get_chat_history(input_data, expected_data, assert_response_fn):
    """先保存聊天记录，再获取验证返回 success=true 且 chat_data 为列表"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)

    # 1. 先保存一条聊天记录
    api_post("api/save_chat_history", json_body=input_payload["save_request"])

    # 2. 获取聊天记录
    result = api_get("api/get_chat_history", params=input_payload["query_params"])
    assert_response_fn(result, expected)

    # 3. 验证 chat_data 是列表
    chat_data = (result.get("json") or {}).get("chat_data")
    assert isinstance(chat_data, list), "chat_data 应为列表, got %r" % type(chat_data)
