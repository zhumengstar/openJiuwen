# -*- coding: utf-8 -*-
"""E2E: AI对话 exam_chat 流式响应验证"""

import json
from pathlib import Path

import pytest
import requests

from api_client import api_stream

CASE_DIR = Path(__file__).parent
INPUT_JSON = CASE_DIR / "input.json"
EXPECTED_JSON = CASE_DIR / "expected.json"


def test_exam_chat(input_data, expected_data):
    """exam_chat 流式对话接口应返回 200（AI 响应内容动态，仅校验状态码）"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)

    conversation_id = input_payload["conversation_id"]

    try:
        result = api_stream(
            "api/exam_chat?conversation_id=%s" % conversation_id,
            json_body=input_payload["request"],
        )
    except requests.exceptions.ConnectionError:
        pytest.skip("AI 后端不可达，Flask 服务连接被重置")

    # 仅校验状态码
    assert result["status_code"] == expected.get("status_code", 200), (
        "status_code: got %r expected %r"
        % (result["status_code"], expected.get("status_code"))
    )
