# -*- coding: utf-8 -*-
"""E2E: 保存聊天记录"""

import json
from pathlib import Path

import pytest

from api_client import api_post

CASE_DIR = Path(__file__).parent
INPUT_JSON = CASE_DIR / "input.json"
EXPECTED_JSON = CASE_DIR / "expected.json"


def test_save_chat_history(input_data, expected_data, assert_response_fn):
    """保存聊天记录应返回 200 + success=true + message=聊天记录保存成功"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)

    result = api_post("api/save_chat_history", json_body=input_payload["request"])
    assert_response_fn(result, expected)
