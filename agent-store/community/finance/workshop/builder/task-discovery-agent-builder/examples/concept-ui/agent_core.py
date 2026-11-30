# -*- coding: utf-8 -*-
"""「找事」Agent 核心：ReAct 循环 + 工具调用 + SOP 驱动。

基于 LLM 接缝（build_model），Agent 通过 system prompt 中的 SOP 指导行为，
自主选择调用工具获取信息，综合多轮工具结果给出证据化回答。
工具是普通 Python 函数，由装配方注入——数据/代码分离。
"""

from __future__ import annotations

import asyncio
import json
import re
from dataclasses import dataclass, field
from typing import Any, Callable

_MAX_ITERATIONS = 8


@dataclass(frozen=True)
class AgentStep:
    """一次工具调用的记录（trace 展示用）。"""

    tool: str
    args_json: str
    result_snippet: str


@dataclass
class AgentResponse:
    """Agent 最终回答 + 推理步骤轨迹。"""

    answer: str
    steps: list[AgentStep] = field(default_factory=list)


def _text_of(response: Any) -> str:
    """从 LLM 响应对象中提取文本（兼容 parser_content / str / list）。"""
    parsed = getattr(response, "parser_content", None)
    if isinstance(parsed, dict):
        return json.dumps(parsed, ensure_ascii=False)
    content = getattr(response, "content", None)
    if isinstance(content, list):
        content = "".join(str(piece) for piece in content)
    return str(content or "").strip()


def _try_parse_tool_call(text: str) -> dict | None:
    """从 LLM 文本中提取工具调用 JSON（兼容混合文本/纯 JSON/markdown 包裹）。"""
    # 1) 全文精确解析
    stripped = text.strip()
    if stripped.startswith("```"):
        stripped = stripped.strip("`")
        if stripped.startswith("json"):
            stripped = stripped[4:]
    try:
        payload = json.loads(stripped)
        if isinstance(payload, dict) and payload.get("tool"):
            return payload
    except json.JSONDecodeError:
        pass
    # 2) 混合文本：正则提取 {"tool": ..., "args": {...}} 块
    match = re.search(
        r'\{"tool"\s*:\s*"[^"]+"\s*,\s*"args"\s*:\s*\{[^{}]*\}\s*\}', text)
    if match:
        try:
            payload = json.loads(match.group())
            if isinstance(payload, dict) and payload.get("tool"):
                return payload
        except json.JSONDecodeError:
            pass
    return None


class AgentCore:
    """ReAct 工具调用 Agent：LLM 推理 → 调工具 → 观察 → 循环 → 回答。

    model: LLM 实例（build_model 接缝，须有 async invoke）；
    tools: {工具名: (描述, 参数说明, callable)}；
    sop:   system prompt（找事标准操作流程 + 工具使用说明）。
    """

    def __init__(
        self,
        model: Any,
        tools: dict[str, tuple[str, str, Callable]],
        sop: str,
        *,
        max_iterations: int = _MAX_ITERATIONS,
    ) -> None:
        self._model = model
        self._tools = tools
        self._sop = sop
        self._max_iterations = max_iterations

    def _system_prompt(self) -> str:
        tool_lines = []
        for name, (desc, params, _fn) in self._tools.items():
            tool_lines.append(f"- {name}: {desc}\n  参数: {params}")
        tools_text = "\n".join(tool_lines)
        return (
            f"{self._sop}\n\n"
            f"## 可用工具\n{tools_text}\n\n"
            "## 工具调用格式\n"
            "需要获取信息时，只返回 JSON（不要其他文字）：\n"
            '{"tool": "工具名", "args": {"参数名": "值"}}\n\n'
            "## 检索技巧\n"
            "- 检索词用 2-4 字短关键词，多个词用空格分隔（如：大模型 首席专家）。\n"
            "- 工具未命中时换更短关键词或换其他工具，不要用相同参数重复调用。\n\n"
            "## 最终回答\n"
            "信息足够时，直接用自然中文回答（不要 JSON 格式）。"
            "每条结论必须附带来源定位。无证据支撑不回答。"
        )

    def run(
        self,
        question: str,
        history: list[dict[str, str]] | None = None,
    ) -> AgentResponse:
        """执行 Agent：ReAct 循环直到给出最终回答或达到最大轮次。

        history: 多轮对话历史 [{"role": "user"|"assistant", "content": "..."}]
        """
        messages: list[dict[str, str]] = [
            {"role": "system", "content": self._system_prompt()},
        ]
        if history:
            messages.extend(history)
        messages.append({"role": "user", "content": question})

        steps: list[AgentStep] = []
        final_answer = ""

        for _ in range(self._max_iterations):
            response = asyncio.run(self._invoke(messages))
            text = _text_of(response)

            tool_call = _try_parse_tool_call(text)
            if tool_call is None:
                final_answer = text
                break

            tool_name = str(tool_call.get("tool", ""))
            tool_entry = self._tools.get(tool_name)
            if tool_entry is None:
                messages.append({"role": "assistant", "content": text})
                messages.append({"role": "user",
                                 "content": f"工具 {tool_name} 不存在，请换一个工具或直接回答。"})
                continue

            _desc, _params, fn = tool_entry
            args = tool_call.get("args", {})
            try:
                raw = fn(**args)
                result_text = json.dumps(raw, ensure_ascii=False, default=str)
            except Exception as exc:  # noqa: BLE001
                result_text = f"工具执行失败：{exc}"

            steps.append(AgentStep(
                tool=tool_name,
                args_json=json.dumps(args, ensure_ascii=False),
                result_snippet=result_text[:200],
            ))
            messages.append({"role": "assistant", "content": text})
            messages.append({"role": "user",
                             "content": f"工具 {tool_name} 返回：\n{result_text}"})
        else:
            final_answer = "已达到最大推理轮次。"

        return AgentResponse(answer=final_answer, steps=steps)

    async def _invoke(self, messages: list[dict]) -> Any:
        return await self._model.invoke(messages, temperature=0.0, max_tokens=2000)
