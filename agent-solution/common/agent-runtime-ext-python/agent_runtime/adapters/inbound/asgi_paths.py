# coding: utf-8

"""ASGI 作用域里的路由路径：去掉部署前缀之后的那一段。

ASGI 作用域的 `path` 含 `root_path`（部署前缀，如 `uvicorn --root-path /proxy`），框架路由
匹配用的是去掉前缀之后的路径（Starlette `get_route_path`）。入站侧凡是自己按路径判「这是不是
某条路由」的地方——报文尺寸预检、并发准入、轨迹根跨度的拦截与实例选择——都必须用同一条规则，
否则带前缀部署下路径永远比不上，这些能力整段失效，而路由照常命中、请求照常执行。
"""
from __future__ import annotations

from typing import Any, Mapping


def route_path(scope: Mapping[str, Any]) -> str:
    """去掉部署前缀后的路由路径；没有前缀、或路径不以前缀开头时原样返回。"""
    path = scope.get("path") or ""
    root_path = scope.get("root_path")
    if not isinstance(root_path, str) or not root_path or not path.startswith(root_path):
        return path
    if path == root_path:
        return ""
    if path[len(root_path)] == "/":
        return path[len(root_path):]
    return path


__all__ = ["route_path"]
