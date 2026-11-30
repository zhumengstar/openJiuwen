# -*- coding: utf-8 -*-
"""聊天分析保存模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py save_chat_analysis 路由中的纯逻辑：
- 构建保存数据（行 230-236）：提取 index/utterance/classification/reason/stage 字段
- 读取已有数据列表，追加新条目后写回（行 238-256）
"""

from __future__ import annotations

import pytest


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.save_chat_analysis 的纯逻辑
# ---------------------------------------------------------------------------

def _build_save_data(data: dict) -> dict:
    """镜像 web_app.save_chat_analysis（行 230-236）：
    save_data = {
        'index': data.get('index'),
        'utterance': data.get('utterance'),
        'classification': data.get('classification'),
        'reason': data.get('reason'),
        'stage': data.get('stage', '')
    }
    """
    return {
        "index": data.get("index"),
        "utterance": data.get("utterance"),
        "classification": data.get("classification"),
        "reason": data.get("reason"),
        "stage": data.get("stage", ""),
    }


def _merge_existing_data(existing: list, new_item: dict) -> list:
    """镜像 web_app.save_chat_analysis（行 238-256）：
    existing_data = []  # 读取现有文件，若不存在或解析失败则初始化为空列表
    if not isinstance(existing_data, list):
        existing_data = []
    existing_data.append(save_data)  # 追加新数据
    """
    if not isinstance(existing, list):
        existing = []
    result = list(existing)
    result.append(new_item)
    return result


# ---------------------------------------------------------------------------
# 字段提取
# ---------------------------------------------------------------------------

def test_all_fields_extracted():
    """所有字段应被正确提取到 save_data 中。"""
    data = {
        "index": 3,
        "utterance": "您好，我是保险顾问",
        "classification": "goodcase",
        "reason": "开场专业",
        "stage": "约访",
    }
    save_data = _build_save_data(data)
    assert save_data["index"] == 3
    assert save_data["utterance"] == "您好，我是保险顾问"
    assert save_data["classification"] == "goodcase"
    assert save_data["reason"] == "开场专业"
    assert save_data["stage"] == "约访"


def test_default_stage_empty_string():
    """缺少 stage 字段时默认为空字符串。"""
    data = {"index": 1, "utterance": "你好", "classification": "goodcase", "reason": "测试"}
    save_data = _build_save_data(data)
    assert save_data["stage"] == ""


def test_existing_data_preserved_on_append():
    """追加新数据时应保留已有数据。"""
    existing = [
        {"index": 1, "utterance": "第一条", "classification": "goodcase", "reason": "r1", "stage": "约访"},
        {"index": 2, "utterance": "第二条", "classification": "badcase", "reason": "r2", "stage": "需求"},
    ]
    new_item = {"index": 3, "utterance": "第三条", "classification": "goodcase", "reason": "r3", "stage": "约访"}
    result = _merge_existing_data(existing, new_item)
    assert len(result) == 3
    assert result[0]["utterance"] == "第一条"
    assert result[1]["utterance"] == "第二条"
    assert result[2]["utterance"] == "第三条"
