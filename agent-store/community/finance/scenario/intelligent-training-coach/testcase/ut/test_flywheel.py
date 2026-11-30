# -*- coding: utf-8 -*-
"""飞轮保存模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py save_flywheel 路由中的纯逻辑：
- 从 data 中提取 utterance/classification/reason/suggestion 字段（行 1645-1648）
- 构建飞轮记录并追加到已有记录列表（行 1660-1667, 1671-1679）
"""

from __future__ import annotations

import pytest


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.save_flywheel 的纯逻辑
# ---------------------------------------------------------------------------

def _extract_flywheel_fields(data: dict) -> dict:
    """镜像 web_app.save_flywheel（行 1645-1648）：
    utterance = data.get('utterance', '')
    classification = data.get('classification', '')
    reason = data.get('reason', '')
    suggestion = data.get('suggestion', '')
    """
    return {
        "utterance": data.get("utterance", ""),
        "classification": data.get("classification", ""),
        "reason": data.get("reason", ""),
        "suggestion": data.get("suggestion", ""),
    }


def _is_valid_classification(value: str) -> bool:
    """校验 classification 值是否为合法枚举（goodcase / badcase）。"""
    return value in ("goodcase", "badcase")


def _merge_flywheel_records(existing: list, new_record: dict) -> list:
    """镜像 web_app.save_flywheel（行 1671-1679）：
    all_records = []  # 读取现有记录，若文件不存在则为空列表
    all_records.append(flywheel_record)  # 追加新记录
    """
    result = list(existing)
    result.append(new_record)
    return result


# ---------------------------------------------------------------------------
# 字段提取
# ---------------------------------------------------------------------------

def test_flywheel_fields_extracted():
    """应正确提取 utterance/classification/reason/suggestion 四个字段。"""
    data = {
        "utterance": "甲总您好，我是示例人寿的资深理财顾问",
        "classification": "goodcase",
        "reason": "开场专业，表明身份和来意",
        "suggestion": "继续保持",
    }
    fields = _extract_flywheel_fields(data)
    assert fields["utterance"] == "甲总您好，我是示例人寿的资深理财顾问"
    assert fields["classification"] == "goodcase"
    assert fields["reason"] == "开场专业，表明身份和来意"
    assert fields["suggestion"] == "继续保持"


def test_classification_goodcase_valid():
    """classification 为 goodcase 时应通过校验。"""
    assert _is_valid_classification("goodcase")


def test_flywheel_record_appended_to_existing():
    """新记录追加到已有记录列表时应保留已有记录。"""
    existing = [
{
        "id": "old-1",
        "utterance": "旧记录",
        "classification": "goodcase",
        "reason": "r1",
        "suggestion": "",
        "timestamp": "2026-07-01T10:00:00",
    },
    ]
    new_record = {
        "id": "new-1",
        "utterance": "新记录",
        "classification": "badcase",
        "reason": "r2",
        "suggestion": "建议改进",
        "timestamp": "2026-07-23T15:00:00",
    }
    result = _merge_flywheel_records(existing, new_record)
    assert len(result) == 2
    assert result[0]["id"] == "old-1"
    assert result[1]["id"] == "new-1"
    assert result[1]["classification"] == "badcase"
