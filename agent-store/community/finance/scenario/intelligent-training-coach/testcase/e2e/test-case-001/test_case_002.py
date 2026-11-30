# -*- coding: utf-8 -*-
"""E2E: 客户画像 CRUD 全流程"""

import json
from pathlib import Path
from urllib.parse import quote

import pytest

from api_client import api_post, api_get, api_put, api_delete

CASE_DIR = Path(__file__).parent
INPUT_JSON = CASE_DIR / "input.json"
EXPECTED_JSON = CASE_DIR / "expected.json"


def test_customer_profile_crud(input_data, expected_data, assert_response_fn):
    """客户画像 创建 → 查询 → 更新 → 删除 全流程"""
    input_payload = input_data(CASE_DIR)
    expected = expected_data(CASE_DIR)

    customer_name = input_payload["customer_name"]
    encoded_name = quote(customer_name, safe="")

    # 1. 创建客户画像
    result = api_post("api/customer_profiles", json_body=input_payload["create"]["request"])
    assert_response_fn(result, expected["create"])

    # 2. 查询验证
    result = api_get("api/customer_profiles")
    assert_response_fn(result, expected["get"])

    # 3. 更新客户画像
    result = api_put(
        "api/customer_profiles/%s" % encoded_name,
        json_body=input_payload["update"]["request"],
    )
    assert_response_fn(result, expected["update"])

    # 4. 删除清理
    result = api_delete("api/customer_profiles/%s" % encoded_name)
    assert_response_fn(result, expected["delete"])
