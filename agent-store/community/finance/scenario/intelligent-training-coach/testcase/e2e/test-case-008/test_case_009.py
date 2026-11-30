# -*- coding: utf-8 -*-
"""E2E: 聊天分析结果保存 (save_chat_analysis)"""

import json
from pathlib import Path

import pytest

from api_client import api_post

CASE_DIR = Path(__file__).parent


def test_save_chat_analysis(input_data, expected_data, assert_response_fn):
    """save_chat_analysis 保存聊天分析结果：验证 success=true 且 message 字段匹配。"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)
    result = api_post("api/save_chat_analysis", json_body=input_payload["request"])
    assert_response_fn(result, expected)
