# -*- coding: utf-8 -*-
"""知识文件模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py 中知识文件相关路由的纯逻辑：
- POST /api/save_knowledge_file（行 1819-1840）：扩展名移除、特殊字符清理、追加 .json
- POST /api/update_knowledge_file（行 196）：路径安全校验
"""

from __future__ import annotations

import os
import re

import pytest


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.py 中知识文件相关路由的纯逻辑
# ---------------------------------------------------------------------------

def _sanitize_file_name(original_name: str) -> str:
    r"""镜像 web_app.save_knowledge_file（行 1819-1822, 1837-1840）：
    original_file_name = data.get('originalFileName', 'unknown')
    if '.' in original_file_name:
        original_file_name = os.path.splitext(original_file_name)[0]
    safe_file_name = re.sub(r'[^\w\s-]', '_', original_file_name)
    file_name = f"{safe_file_name}.json"
    """
    name = original_name or "unknown"
    if "." in name:
        name = os.path.splitext(name)[0]
    safe_file_name = re.sub(r"[^\w\s-]", "_", name)
    return f"{safe_file_name}.json"


def _validate_path_safety(file_name: str) -> bool:
    """镜像 web_app.update_knowledge_file（行 196）：
    file_path = os.path.join(learn_knowledge_dir, file_name)
    if not os.path.basename(file_path) == file_name → 400 "无效的文件名"
    os.path.basename 会剥离路径分隔符，因此含 ../ 的文件名不等于自身。
    """
    file_path = os.path.join("/fake/learn_knowledge", file_name)
    return os.path.basename(file_path) == file_name


# ---------------------------------------------------------------------------
# 保存逻辑：扩展名移除与特殊字符清理
# ---------------------------------------------------------------------------

def test_extension_removed():
    """os.path.splitext 应移除文件扩展名并追加 .json。"""
    assert _sanitize_file_name("示例保险_示例产品.json") == "示例保险_示例产品.json"
    assert _sanitize_file_name("产品介绍.txt") == "产品介绍.json"


def test_special_char_sanitization():
    """特殊字符（如 :、/）应被 re.sub 替换为下划线。"""
    result = _sanitize_file_name("产品:v2/测试.docx")
    assert ":" not in result
    assert "/" not in result
    assert result.endswith(".json")


# ---------------------------------------------------------------------------
# 更新逻辑：路径安全校验
# ---------------------------------------------------------------------------

def test_path_traversal_rejected():
    """含路径遍历（../）的文件名应未通过安全校验。"""
    assert not _validate_path_safety("../../etc/passwd")
