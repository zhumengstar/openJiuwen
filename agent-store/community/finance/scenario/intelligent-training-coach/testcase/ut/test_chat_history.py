# -*- coding: utf-8 -*-
"""聊天记录模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py save_chat_history 路由中的纯逻辑：
- 文件名生成（行 1020-1026）：finished 带时间戳，ongoing 不带
- 数据格式化（行 1032-1044）：提取 stage/saler/customer/next_rule，过滤空内容项
"""

from __future__ import annotations

import re
from datetime import datetime, timezone

import pytest


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.save_chat_history 的纯逻辑
# ---------------------------------------------------------------------------

def _build_chat_filename(customer_name: str, conversation_id: str,
                         is_finished: bool) -> str:
    """镜像 web_app.save_chat_history 文件名生成逻辑（行 1020-1026）：
    if is_finished:
        timestamp = int(datetime.now(timezone.utc).timestamp())
        new_filename = f"chat_history_{customer_name}_{conversation_id}_finished_{timestamp}.json"
    else:
        new_filename = f"chat_history_{customer_name}_{conversation_id}_ongoing.json"
    """
    if is_finished:
        timestamp = int(datetime.now(timezone.utc).timestamp())
        return f"chat_history_{customer_name}_{conversation_id}_finished_{timestamp}.json"
    return f"chat_history_{customer_name}_{conversation_id}_ongoing.json"


def _format_chat_data(chat_data: list) -> list:
    """镜像 web_app.save_chat_history 数据格式化逻辑（行 1032-1044）：
    遍历 chat_data，提取 stage/saler/customer/next_rule，
    仅当 saler 或 customer 非空时保留该条目。
    stage 默认值镜像行 1005：data.get('stage', '未知阶段')。
    """
    stage = "未知阶段"
    formatted_data = []
    for item in chat_data:
        if isinstance(item, dict):
            formatted_item = {
                "stage": item.get("stage", stage),
                "saler": item.get("saler", ""),
                "customer": item.get("customer", ""),
                "next_rule": item.get("next_rule", ""),
            }
            if formatted_item["saler"] or formatted_item["customer"]:
                formatted_data.append(formatted_item)
    return formatted_data


# ---------------------------------------------------------------------------
# 文件名生成
# ---------------------------------------------------------------------------

def test_ongoing_filename_format():
    """ongoing 状态文件名应包含 ongoing 且不含 finished。"""
    filename = _build_chat_filename("客户乙", "conv-001", is_finished=False)
    assert filename == "chat_history_客户乙_conv-001_ongoing.json"
    assert "ongoing" in filename
    assert "finished" not in filename


def test_finished_filename_contains_timestamp():
    """finished 状态文件名应包含 finished 和时间戳。"""
    filename = _build_chat_filename("客户乙", "conv-001", is_finished=True)
    assert "finished" in filename
    assert re.search(r"_finished_\d+\.json$", filename)


# ---------------------------------------------------------------------------
# 数据格式化
# ---------------------------------------------------------------------------

def test_empty_data_filtered_out():
    """saler 和 customer 均为空的条目应被过滤。"""
    chat_data = [
        {"saler": "你好", "customer": "请讲"},
        {"saler": "", "customer": ""},
        {"next_rule": "规则A"},
    ]
    result = _format_chat_data(chat_data)
    assert len(result) == 1
    assert result[0]["saler"] == "你好"
