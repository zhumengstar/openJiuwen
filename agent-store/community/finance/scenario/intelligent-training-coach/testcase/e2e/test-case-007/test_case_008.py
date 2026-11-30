# -*- coding: utf-8 -*-
"""E2E: 配置管理 — NLP 配置保存→回读验证"""

from pathlib import Path

from api_client import api_get, api_post

CASE_DIR = Path(__file__).parent


def test_save_and_verify_nlp_config(input_data, expected_data, assert_response_fn):
    """save_nlp_config 保存后通过 get_nlp_config 验证 model 字段一致。"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)
    nlp_config = input_payload["nlp_config"]
    # 1. 保存配置
    save_result = api_post("api/save_nlp_config", json_body=nlp_config)
    assert_response_fn(save_result, expected)
    # 2. 读取验证 model 字段
    get_result = api_get("api/get_nlp_config")
    assert get_result["status_code"] == expected["status_code"], (
        "get_nlp_config status_code: got %r expected %r"
        % (get_result["status_code"], expected["status_code"])
    )
    resp_json = get_result.get("json") or {}
    assert resp_json.get("model") == nlp_config["model"], (
        "model: got %r expected %r" % (resp_json.get("model"), nlp_config["model"])
    )
