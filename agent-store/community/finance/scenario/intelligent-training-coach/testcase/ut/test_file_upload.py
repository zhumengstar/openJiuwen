# -*- coding: utf-8 -*-
"""文件上传模块纯单元测试（无 LLM、无 HTTP）。

镜像 web_app.py upload_file 路由中的纯逻辑：
- file 字段缺失 → 400 "没有文件被上传"（行 479-490）
- file.filename 为空 → 400 "文件名不能为空"（行 486）
- fileName 默认取 file.filename，filePath 默认取 '/uploads/'（行 493-494）
"""

from __future__ import annotations

import pytest


# ---------------------------------------------------------------------------
# 测试辅助函数：镜像 web_app.upload_file 的纯逻辑
# ---------------------------------------------------------------------------

def _validate_upload_request(files_dict: dict) -> tuple[bool, str]:
    """镜像 web_app.upload_file（行 479-490）：
    if 'file' not in request.files → 400 "没有文件被上传"
    file = request.files['file']
    if file.filename == '' → 400 "文件名不能为空"
    返回 (is_valid, error_msg)。
    """
    if "file" not in files_dict:
        return False, "没有文件被上传"
    file = files_dict["file"]
    if not file.get("filename"):
        return False, "文件名不能为空"
    return True, ""


def _get_upload_params(form_data: dict, file: dict) -> tuple[str, str]:
    """镜像 web_app.upload_file（行 493-494）：
    file_name = request.form.get('fileName', file.filename)
    file_path = request.form.get('filePath', '/uploads/')
    返回 (fileName, filePath)。
    """
    file_name = form_data.get("fileName", file.get("filename"))
    file_path = form_data.get("filePath", "/uploads/")
    return file_name, file_path


# ---------------------------------------------------------------------------
# 上传校验
# ---------------------------------------------------------------------------

def test_missing_file_field_rejected():
    """缺少 file 字段应被拒绝并返回正确错误信息。"""
    is_valid, error = _validate_upload_request({})
    assert not is_valid
    assert error == "没有文件被上传"


def test_empty_filename_rejected():
    """file.filename 为空字符串应被拒绝。"""
    is_valid, error = _validate_upload_request({"file": {"filename": ""}})
    assert not is_valid
    assert error == "文件名不能为空"


def test_default_values_applied():
    """未传 fileName 和 filePath 时应使用默认值。"""
    file = {"filename": "report.pdf"}
    file_name, file_path = _get_upload_params({}, file)
    assert file_name == "report.pdf"
    assert file_path == "/uploads/"
