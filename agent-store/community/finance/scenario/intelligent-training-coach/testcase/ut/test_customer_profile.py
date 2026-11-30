# -*- coding: utf-8 -*-
"""客户画像模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py 中客户画像相关路由的纯逻辑：
- POST /api/customer_profiles（行 1342-1344）：customer 不能为空、name 不能为空
- conversation_id 安全校验（行 848）：正则 ^[a-zA-Z0-9_()-]+$
"""

from __future__ import annotations

import re

import pytest


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.py 中客户画像相关路由的纯逻辑
# ---------------------------------------------------------------------------

def _validate_customer(data: dict) -> tuple[bool, str]:
    """镜像 web_app.add_customer_profile（行 1342-1344）：
    customer = data.get('customer')
    if not customer or not customer.get('name') → 400 "客户姓名不能为空"
    返回 (is_valid, error_msg)。
    """
    customer = data.get("customer")
    if not customer or not customer.get("name"):
        return False, "客户姓名不能为空"
    return True, ""


def _validate_conversation_id(conversation_id: str) -> bool:
    """镜像 web_app.py 行 848 的 conversation_id 安全校验：
    if not re.match(r'^[a-zA-Z0-9_()-]+$', conversation_id) → 使用默认值
    """
    return bool(re.match(r"^[a-zA-Z0-9_()-]+$", conversation_id or ""))


# ---------------------------------------------------------------------------
# 客户校验
# ---------------------------------------------------------------------------

def test_empty_customer_name_rejected():
    """customer 对象 name 为空字符串应被拒绝。"""
    is_valid, error = _validate_customer({"customer": {"name": ""}})
    assert not is_valid
    assert error == "客户姓名不能为空"


def test_valid_customer_passes():
    """含非空 name 的 customer 对象应通过校验。"""
    is_valid, error = _validate_customer({"customer": {"name": "客户甲", "age": "30"}})
    assert is_valid
    assert error == ""


def test_conversation_id_invalid_chars_rejected():
    """含特殊字符（如 !@#）的 conversation_id 应未通过正则校验。"""
    assert not _validate_conversation_id("conv!@#")
