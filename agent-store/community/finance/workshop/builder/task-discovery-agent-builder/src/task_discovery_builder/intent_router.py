"""意图路由层：级联第 3 层 —— 快路径未命中时的 LLM 意图判别 + 实体槽位。

设计约束（!84 十五问测试暴露的召回缺口与「落实」错误范围风险的解法）：
- openjiwen Model 接缝复用 `llm_extract.build_model` 配置模式；未配置即
  整层旁路（路由器为 None），现网行为逐字节不变；
- 结构化输出 `{intent, slots.entity, confidence}` 为候选契约（同 PR 冻结），
  防御性解析 + 有限重试；LLM 失败时 `route()` 返回 None = 调用方回退现网
  行为，不虚构路由；
- 意图判别与实体抽取一次调用同时完成：实体槽位喂给 HOP-1 过滤
  （正则 `[和与]X开会` 退为兜底），解锁「落实」类问法的安全收录。
"""

from __future__ import annotations

import asyncio
import json
import re
import threading
from dataclasses import dataclass
from typing import Any

from .deep_search import est_tokens
from .llm_extract import ModelSettings, _message_text, build_model

_MAX_ATTEMPTS = 2

INTENT_COMMITMENT = "commitment-tracking"
INTENT_PERSONAL = "personal-schedule"
INTENT_FIND_PERSON = "find-person"
INTENT_OUT_OF_SCOPE = "out-of-scope"
INTENTS: tuple[str, ...] = (
    INTENT_COMMITMENT, INTENT_PERSONAL, INTENT_FIND_PERSON, INTENT_OUT_OF_SCOPE,
)

_PROMPT_TEMPLATE = (
    "你是「找事」助手的问题意图判别器。把用户问句判别为四类意图之一，并抽取"
    "问句中提到的会议/项目/领域/部门实体：\n"
    "1. commitment-tracking：追问承诺/遗留事项/交代任务的落实与进展"
    "（如「答应的事进展如何」「遗留事项记在我头上」「定的那些事都落实了吗」"
    "「要交的报告到哪一步了」）；\n"
    "2. personal-schedule：查询日程/待办/安排本身（如「我今天的工作安排」）；\n"
    "3. find-person：找人/任职/分工查询——谁在某个岗位、谁负责某领域、"
    "项目组谁负责什么（如「分管信贷的领导是谁」「首席专家聘的是谁」"
    "「项目组组长和成员定了吗」「某专项的项目组成员有哪些人」）；\n"
    "4. out-of-scope：以上都不是（如订会议室、写周报、天气）。\n"
    "实体：问句点名的会议/项目/领域/部门名称"
    "（如「启动会」「与客户X的方案沟通会」「信贷」「大模型领域」）；"
    "报告、材料、任务名不是实体。"
    "问句没有点名会议或项目时 entity 为空字符串。"
    "time_range：问句中的时间范围表达，语义接近"
    "「今天」或「近期（约 7~30 天内）」时归一化为该词"
    "（如 这周/未来一周→近期），否则填原文表达，没有则为空字符串。"
    "只返回 JSON："
    '{"intent":"commitment-tracking|personal-schedule|find-person|out-of-scope",'
    '"entity":"会议/项目/领域/部门名或空","time_range":"时间表达或空","confidence":0到1}。问句：\n'
)


@dataclass(frozen=True)
class IntentResult:
    """意图判别结果（候选契约：intent/slots/confidence + 可观测 backend/用量）。

    intent="unrouted" 表示 LLM 判别失败（backend=fallback），调用方回退现网
    行为；llm_calls/tokens_estimate 上报真实模型成本（含失败尝试的 prompt），
    供预算收据记账（!86 评审 M5）。
    """

    intent: str  # INTENTS 之一或 "unrouted"（判别失败回退）
    entity: str = ""  # 抽取的会议/项目实体，可为空
    entity_is_meeting_filter: bool = True
    # False 表示保留原文，供下游按承诺文本核验；不能直接拿去过滤会议标题。
    time_range: str = ""  # 抽取的时间范围表达（今天/近期/这周…），可为空
    confidence: float = 0.0
    backend: str = "fallback"  # llm | fallback
    llm_calls: int = 0  # 实际模型调用次数（含重试）
    tokens_estimate: int = 0  # 实际 prompt+响应 token 估算合计


def build_intent_router(settings: ModelSettings | None) -> "LlmIntentRouter | None":
    """装配意图路由；未配置或缺少 openjiuwen 时返回 None。"""

    if settings is None:
        return None
    try:
        model = build_model(settings)
    except RuntimeError:
        return None
    return LlmIntentRouter(model)


class LlmIntentRouter:
    """LLM 意图判别 + 实体槽位抽取（同步门面，事件循环内自动投线程）。"""

    def __init__(self, model: Any) -> None:
        self._model = model
        self._lock = threading.Lock()
        self.llm_calls = 0

    def route(self, question: str) -> IntentResult:
        """判别问句意图；失败时返回携带真实用量的回退结果。"""

        try:
            asyncio.get_running_loop()
        except RuntimeError:
            return self._route_sync(str(question))
        return _run_in_worker_thread(self._route_sync, str(question))

    def _route_sync(self, question: str) -> IntentResult:
        usage = _UsageBuilder()
        last_error: Exception | None = None
        for _ in range(_MAX_ATTEMPTS):
            prompt = _PROMPT_TEMPLATE + question
            usage.count_attempt(est_tokens(prompt))
            try:
                with self._lock:
                    self.llm_calls += 1
                response = asyncio.run(self._invoke_model(prompt))
                usage.add_response_tokens(est_tokens(_message_text(response)))
                return self._parse_intent(response, usage)
            except Exception as exc:  # noqa: BLE001 - 判别失败统一走回退
                last_error = exc
        del last_error
        return IntentResult(intent="unrouted", backend="fallback",
                            llm_calls=usage.llm_calls,
                            tokens_estimate=usage.tokens_estimate)

    async def _invoke_model(self, prompt: str) -> Any:
        return await self._model.invoke(
            [{"role": "user", "content": prompt}],
            temperature=0.0,
            max_tokens=300,
        )

    @staticmethod
    def _parse_intent(response: Any, usage: _UsageBuilder) -> IntentResult:
        payload = _as_json_dict(response)
        if payload is None:
            raise ValueError("意图判别响应不是 JSON 对象")
        intent = str(payload.get("intent", "")).strip()
        if intent not in INTENTS:
            raise ValueError(f"未知意图：{intent or '缺失'}")
        entity, entity_is_meeting_filter = _classify_entity(
            str(payload.get("entity", "") or "").strip()
        )
        time_range = str(payload.get("time_range", "") or "").strip()
        try:
            confidence = max(0.0, min(1.0, float(payload.get("confidence", 0))))
        except (TypeError, ValueError):
            confidence = 0.0
        return IntentResult(intent=intent, entity=entity,
                            entity_is_meeting_filter=entity_is_meeting_filter,
                            time_range=time_range,
                            confidence=confidence, backend="llm",
                            llm_calls=usage.llm_calls,
                            tokens_estimate=usage.tokens_estimate)


@dataclass
class _UsageBuilder:
    """route 过程中的可变用量累积（冻结进 IntentResult 上报，M5）。"""

    llm_calls: int = 0
    tokens_estimate: int = 0

    def count_attempt(self, prompt_tokens: int) -> None:
        self.llm_calls += 1
        self.tokens_estimate += prompt_tokens

    def add_response_tokens(self, tokens: int) -> None:
        self.tokens_estimate += tokens


def _run_in_worker_thread(func, /, *args: Any) -> Any:  # noqa: ANN001, ANN002
    """调用方已在事件循环内时，投无循环工作线程执行并回传结果/异常。"""

    box: dict[str, Any] = {}

    def _runner() -> None:
        try:
            box["value"] = func(*args)
        except BaseException as exc:  # noqa: BLE001 - 必须跨线程原样回传
            box["error"] = exc

    worker = threading.Thread(target=_runner, daemon=True)
    worker.start()
    worker.join()
    if "error" in box:
        raise box["error"]
    return box["value"]


#: 明显任务/文书名标记：这类候选不能直接过滤会议标题，但必须保留原文，
#: 以便下游按承诺文本核验，避免硬清空后丢失用户指定对象。
_TASK_NAME_MARKERS: tuple[str, ...] = (
    "报告", "材料", "文档", "邮件", "周报", "台账", "清单", "纪要", "记录",
)

#: 明确命名的会议/项目后缀；允许其后附版本号、期数或阶段名。
_NAMED_ENTITY_SUFFIXES: tuple[str, ...] = (
    "项目", "专项", "工程", "计划", "系统", "平台", "会议", "启动会", "例会", "周会",
)


_NAMED_ENTITY_TRAILER = re.compile(
    r"(?:\s|[-_]|[（(][^（）()]*[）)]|[vV]?\d+(?:\.\d+)*|"
    r"第?[一二三四五六七八九十0-9]+期|第?[一二三四五六七八九十0-9]+阶段)*$"
)


def _classify_entity(entity: str) -> tuple[str, bool]:
    """保留实体原文，并判断它能否作为会议标题的定向过滤条件。"""

    entity = entity.strip()
    stem = _NAMED_ENTITY_TRAILER.sub("", entity)
    is_named_entity = stem.endswith(_NAMED_ENTITY_SUFFIXES)
    is_task_or_document = any(marker in entity for marker in _TASK_NAME_MARKERS)
    return entity, not (entity and is_task_or_document and not is_named_entity)


def _as_json_dict(response: Any) -> dict[str, Any] | None:
    text = _message_text(response)
    if text.startswith("```"):
        text = text.strip("`")
        if text.startswith("json"):
            text = text[4:]
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        return None
    return payload if isinstance(payload, dict) else None


__all__ = [
    "INTENT_COMMITMENT",
    "INTENT_OUT_OF_SCOPE",
    "INTENT_PERSONAL",
    "INTENTS",
    "IntentResult",
    "LlmIntentRouter",
    "build_intent_router",
]
