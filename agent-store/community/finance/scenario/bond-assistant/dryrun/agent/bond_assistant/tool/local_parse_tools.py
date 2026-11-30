"""解析工具 bond_parse_*（实现位于 agent/bond_quote）。"""

from __future__ import annotations

import json
from typing import Any

from bond_quote import parse_api
from openjiuwen.core.foundation.tool import LocalFunction, ToolCard
from pydantic import BaseModel, Field


def _parse_bccp(bccp_json: str) -> dict[str, Any]:
    if not (bccp_json or "").strip():
        raise ValueError("bccp_json 不能为空")
    data = json.loads(bccp_json)
    if not isinstance(data, dict):
        raise ValueError("bccp_json 须为 JSON 对象")
    return data


class TemplateArgs(BaseModel):
    template_format: str = Field(default="markdown", description="markdown|csv|json|yaml|xlsx")
    variant: str = Field(default="empty", description="empty|sample")


class BccpArgs(BaseModel):
    bccp_json: str = Field(..., description="完整 BCCP JSON 字符串")


def bond_parse_get_input_template(template_format: str = "markdown", variant: str = "empty") -> str:
    body = parse_api.get_input_template(template_format, variant)
    return parse_api.wrap_tool_result(body)


def bond_parse_list_templates() -> str:
    return parse_api.wrap_tool_result(parse_api.list_templates())


def bond_parse_schema() -> str:
    return parse_api.wrap_tool_result(parse_api.schema())


def bond_parse_validate(bccp_json: str) -> str:
    body = parse_api.validate(_parse_bccp(bccp_json))
    return parse_api.wrap_tool_result(body)


def bond_parse_batch(bccp_json: str) -> str:
    body = parse_api.batch(_parse_bccp(bccp_json))
    return parse_api.wrap_tool_result(body)


def build_parse_tools() -> list[LocalFunction]:
    specs = [
        (
            "bond_parse_get_input_template",
            "获取债券群聊语料输入模板",
            TemplateArgs,
            bond_parse_get_input_template,
        ),
        (
            "bond_parse_list_templates",
            "列出可用 BCCP 输入模板",
            None,
            bond_parse_list_templates,
        ),
        (
            "bond_parse_schema",
            "获取 BCCP 契约说明",
            None,
            bond_parse_schema,
        ),
        (
            "bond_parse_validate",
            "校验 BCCP JSON",
            BccpArgs,
            bond_parse_validate,
        ),
        (
            "bond_parse_batch",
            "解析 BCCP，返回 advertisement + quotes",
            BccpArgs,
            bond_parse_batch,
        ),
    ]
    tools: list[LocalFunction] = []
    for name, desc, schema, func in specs:
        card_kwargs: dict[str, Any] = {"name": name, "description": desc, "input_params": None}
        if schema is not None:
            card_kwargs["input_params"] = schema.model_json_schema()
        tools.append(LocalFunction(ToolCard(**card_kwargs), func))
    return tools


# 兼容旧函数名
build_local_parse_tools = build_parse_tools
