# -*- coding: utf-8 -*-
"""E2E：智能陪练 HTTP 客户端（封装 requests 调用 Flask 后端）。"""

from __future__ import annotations

import json
import os
from typing import Any
from urllib.parse import urljoin

import requests


def base_url() -> str:
    explicit = (os.environ.get("TRAINEE_AGENT_URL") or "").strip()
    return explicit.rstrip("/") if explicit else "http://127.0.0.1:5000"


def _url(path: str) -> str:
    return urljoin(base_url().rstrip("/") + "/", path.lstrip("/"))


def health_check() -> bool:
    """检查服务是否可达。"""
    try:
        resp = requests.get(_url("login.html"), timeout=10)
        return resp.status_code == 200
    except Exception:
        return False


def api_get(path: str, params: dict | None = None, timeout: int = 30) -> dict[str, Any]:
    """GET 请求。"""
    resp = requests.get(_url(path), params=params, timeout=timeout)
    return {"status_code": resp.status_code, "json": _safe_json(resp), "text": resp.text}


def api_post(path: str, json_body: dict | None = None, timeout: int = 60) -> dict[str, Any]:
    """POST 请求。"""
    resp = requests.post(_url(path), json=json_body, timeout=timeout)
    return {"status_code": resp.status_code, "json": _safe_json(resp), "text": resp.text}


def api_put(path: str, json_body: dict | None = None, timeout: int = 30) -> dict[str, Any]:
    """PUT 请求。"""
    resp = requests.put(_url(path), json=json_body, timeout=timeout)
    return {"status_code": resp.status_code, "json": _safe_json(resp), "text": resp.text}


def api_delete(path: str, timeout: int = 30) -> dict[str, Any]:
    """DELETE 请求。"""
    resp = requests.delete(_url(path), timeout=timeout)
    return {"status_code": resp.status_code, "json": _safe_json(resp), "text": resp.text}


def api_stream(path: str, json_body: dict | None = None, timeout: int = 120) -> dict[str, Any]:
    """SSE 流式请求，收集所有 data 事件。"""
    resp = requests.post(
        _url(path), json=json_body, timeout=timeout, stream=True
    )
    chunks: list[str] = []
    done = False
    error = None
    for line in resp.iter_lines(decode_unicode=True):
        if not line:
            continue
        if line.startswith("data:"):
            data_str = line[5:].strip()
            try:
                data = json.loads(data_str)
                if data.get("done"):
                    done = True
                    break
                if data.get("error"):
                    error = data["error"]
                    break
                text = data.get("text") or data.get("chunk") or ""
                if text:
                    chunks.append(text)
            except json.JSONDecodeError:
                chunks.append(data_str)
    return {
        "status_code": resp.status_code,
        "chunks": chunks,
        "full_text": "".join(chunks),
        "done": done,
        "error": error,
    }


def _safe_json(resp: requests.Response) -> Any:
    try:
        return resp.json()
    except Exception:
        return None
