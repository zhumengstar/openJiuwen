# -*- coding: utf-8 -*-
"""E2E: 知识文件管理 — 保存→读取验证"""

from pathlib import Path

from api_client import api_get, api_post

CASE_DIR = Path(__file__).parent


def test_save_and_get_knowledge_file(input_data, expected_data, assert_response_fn):
    """save_knowledge_file + get_knowledge_file_content：保存后读取验证。"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)
    # 保存知识文件
    save_result = api_post(
        "api/save_knowledge_file",
        json_body=input_payload["save_request"],
    )
    assert_response_fn(save_result, expected)
    # 读取文件内容
    file_name = input_payload["query_file_name"]
    get_result = api_get(
        "api/get_knowledge_file_content",
        params={"fileName": file_name},
    )
    assert get_result["status_code"] == expected["status_code"], (
        "get content status_code: got %r expected %r"
        % (get_result["status_code"], expected["status_code"])
    )
    resp_json = get_result.get("json") or {}
    assert resp_json.get("success") is True, (
        "get content success: got %r expected True" % resp_json.get("success")
    )
