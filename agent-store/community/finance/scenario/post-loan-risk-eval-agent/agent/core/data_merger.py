"""
数据合并器
===========
将 外部数据MCP + 行内数据MCP 的返回结果合并为引擎可用的统一数据对象。
Agent 工作流：fetch_external_data + fetch_internal_data -> merge -> engine.evaluate。
"""

from __future__ import annotations

from typing import Any


def merge_company_data(external: dict, internal: dict) -> dict:
    """合并外部与行内数据。

    - 行内字段覆盖同名的派生占位（如 working_capital_ratio 行内提供优先）。
    - 保留来源标记便于追溯。
    """
    merged: dict[str, Any] = {}
    merged.update(external or {})
    merged.update(internal or {})
    merged["_source_external"] = True
    merged["_source_internal"] = True
    return merged


def merge_from_mcps(company_meta: dict, ext_fn, int_fn) -> dict:
    """便捷调用：用 MCP 客户端函数获取并合并数据。

    company_meta: {name, credit_code, industry_code, region_code, ...}
    ext_fn: callable(company_meta) -> external dict   （MCP external 工具）
    int_fn: callable(credit_code)  -> internal dict   （MCP internal 工具）
    """
    external = ext_fn(company_meta)
    internal = int_fn(company_meta.get("credit_code"))
    return merge_company_data(external, internal)
