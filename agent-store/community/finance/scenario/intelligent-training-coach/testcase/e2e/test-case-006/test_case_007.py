# -*- coding: utf-8 -*-
"""E2E: 阶段点评异步接口 (stage_feedback + stage_feedback_status)"""
import json
from pathlib import Path
import pytest
from api_client import api_post, api_get

CASE_DIR = Path(__file__).parent


def test_stage_feedback(input_data, expected_data, assert_response_fn):
    """stage_feedback 异步阶段点评：验证初始 POST 返回 200，并尝试轮询一次状态。"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)
    conv_id = input_payload.get("conversation_id", "e2e-conv-007")
    result = api_post(
        "api/stage_feedback?conversation_id=%s" % conv_id,
        json_body=input_payload["request"],
    )
    # 初始 POST 必须返回 200（异步端点立即响应）
    assert result["status_code"] == expected["status_code"], (
        "status_code: got %r expected %r" % (result["status_code"], expected["status_code"])
    )
    # 异步端点返回 conversation_id，尝试轮询一次状态
    resp_json = result.get("json") or {}
    poll_conv_id = resp_json.get("conversation_id", conv_id)
    if poll_conv_id:
        status_result = api_get(
            "api/stage_feedback_status",
            params={"conversation_id": poll_conv_id},
        )
        # 轮询接口本身应返回 200（不强制断言 AI 结果内容）
        assert status_result["status_code"] == 200, (
            "poll status_code: got %r expected 200" % status_result["status_code"]
        )
