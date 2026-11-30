# coding: utf-8
# pylint: disable=protected-access
"""任务对象日志点的判据（Feat-DFX-002b §9 第一条，F46）。

## 这一组判什么

八个日志点的**级别、字段与记录方**逐条对详设 §9：

| 日志点 | 级别 | 字段 | 记录方 |
|---|---|---|---|
| 取到对象 | INFO | 会话标识、创建耗时毫秒、当前活跃对象数 | 处理器 |
| 忙冲突 | WARNING | 会话标识 | 处理器 |
| 创建失败 | ERROR | 会话标识、异常链 | 处理器 |
| 卡片标识不符 | ERROR | 会话标识、期望与实际标识 | 处理器 |
| 销毁成功 | DEBUG | 会话标识、耗时毫秒 | 管理器 |
| 销毁失败 | WARNING | 会话标识、异常类型名 | 管理器 |
| 回调登记清理失败 | WARNING | 会话标识、异常类型名 | 处理器 |
| 外来或陈旧令牌 | WARNING | — | 处理器 |

「记录方」不是形式问题：销毁成功／失败的耗时与异常只在管理器手里，处理器侧记不了；
而会话标识只有处理器持有，管理器记忙冲突时拿不到。

## 禁止入日志（同一条的末段）

请求内容、凭据、`runtime.request_context` 的值、`destroy` 与回调登记清理抛出的**异常消息**
（只记类型名）。本文件因此对每条日志都断言那几条敏感文本**不在**日志里——只判「有日志」
是最容易写成永远绿的那种判据。

期望值全部取自详设正文，不取自实现的返回值。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.agentcore import handler as handler_module
from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.application import agent_instances as instances_module
from agent_runtime.domain.context import ServeRequest
from agent_runtime.ports.task_agent import TaskAgentRejected

_HANDLER_LOGGER = handler_module._logger.name
_MANAGER_LOGGER = instances_module._logger.name

#: 任何一条任务对象日志都不许出现的文本（详设 §9 末段）。会话标识不在其中——那是必记字段。
_FORBIDDEN = ("runtime.request_context", "正文不该进日志", '{"messages"')


class _Card:
    def __init__(self, agent_id: str) -> None:
        self.id = agent_id


class _Agent:
    def __init__(self, agent_id: str = "agent-1") -> None:
        self.card = _Card(agent_id)
        self.cleared = 0
        self.agent_callback_manager = self

    def clear(self) -> None:
        self.cleared += 1


class _Runner:
    def __init__(self) -> None:
        self.resource_mgr = self

    async def start(self) -> None:
        return None

    async def get_agent(self, agent_id: str):  # noqa: ARG002
        return None

    async def get_workflow(self, agent_id: str):  # noqa: ARG002
        return None

    async def run_agent_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        return
        yield  # pragma: no cover


class _Factory:
    def __init__(self, *, create_raises: Optional[BaseException] = None,
                 destroy_raises: Optional[BaseException] = None,
                 agent_id: str = "agent-1") -> None:
        self._create_raises = create_raises
        self._destroy_raises = destroy_raises
        self._agent_id = agent_id

    def create(self) -> object:
        if self._create_raises is not None:
            raise self._create_raises
        return _Agent(self._agent_id)

    async def destroy(self, agent: object) -> None:  # noqa: ARG002
        if self._destroy_raises is not None:
            raise self._destroy_raises


def _handler(factory: Any) -> AgentCoreHandler:
    return AgentCoreHandler(agent_id="agent-1", runner=_Runner(), agent_factory=factory)


def _request(conversation_id: str = "secret-conv-id") -> ServeRequest:
    return ServeRequest.of_text("正文不该进日志", conversation_id=conversation_id)


def _records(caplog: pytest.LogCaptureFixture, level: int, *needles: str) -> list[logging.LogRecord]:
    return [
        record
        for record in caplog.records
        if record.levelno == level and all(needle in record.getMessage() for needle in needles)
    ]


def _assert_no_forbidden(caplog: pytest.LogCaptureFixture) -> None:
    for record in caplog.records:
        text = record.getMessage()
        rendered = "".join(traceback_text(record))
        for needle in _FORBIDDEN:
            assert needle not in text, f"日志点泄露了禁止入日志的文本：{needle} → {text}"
            assert needle not in rendered, f"异常链里带出禁止入日志的文本：{needle}"


def traceback_text(record: logging.LogRecord) -> list[str]:
    """取出该记录的异常链文本（`exc_info` 渲染后）。"""
    if not record.exc_info:
        return []
    import traceback

    return traceback.format_exception(*record.exc_info)


@pytest.mark.asyncio
async def test_f46_acquired_object_logs_info_with_conversation_cost_and_active_count(caplog):
    """F46「取到对象」：INFO，带会话标识、创建耗时毫秒、当前活跃对象数（= `active_count`）。"""
    caplog.set_level(logging.DEBUG, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory())

    token = await handler.prepare_task(_request())
    assert token is not None

    hits = _records(caplog, logging.INFO, "secret-conv-id")
    assert len(hits) == 1, f"取到对象应记一条 INFO，实得 {[r.getMessage() for r in caplog.records]}"
    text = hits[0].getMessage()
    assert "ms" in text, f"缺创建耗时毫秒：{text}"
    assert f"活跃对象数={handler._instances.active_count}" in text, (  # noqa: SLF001
        f"活跃对象数必须读管理器 `active_count`：{text}"
    )
    _assert_no_forbidden(caplog)
    await handler.complete_task(token)


@pytest.mark.asyncio
async def test_f46_busy_conflict_logs_warning_with_conversation(caplog):
    """F46「忙冲突」：WARNING，带会话标识。"""
    caplog.set_level(logging.WARNING, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory())
    token = await handler.prepare_task(_request())
    caplog.clear()

    with pytest.raises(TaskAgentRejected):
        await handler.prepare_task(_request())

    hits = _records(caplog, logging.WARNING, "secret-conv-id")
    assert hits, f"忙冲突应记 WARNING 且带会话标识，实得 {[r.getMessage() for r in caplog.records]}"
    _assert_no_forbidden(caplog)
    await handler.complete_task(token)


@pytest.mark.asyncio
async def test_f46_creation_failure_logs_error_with_conversation_and_exception_chain(caplog):
    """F46「创建失败」：ERROR，带会话标识与异常链（上游 L2 §2.2 要求创建失败记 ERROR）。"""
    caplog.set_level(logging.ERROR, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory(create_raises=ValueError("create-failed")))

    with pytest.raises(TaskAgentRejected):
        await handler.prepare_task(_request())

    hits = _records(caplog, logging.ERROR, "secret-conv-id")
    assert hits, f"创建失败应记 ERROR 且带会话标识，实得 {[r.getMessage() for r in caplog.records]}"
    assert hits[0].exc_info, "创建失败的 ERROR 必须带异常链"


@pytest.mark.asyncio
async def test_f46_card_id_mismatch_logs_error_with_expected_and_actual(caplog):
    """F46「卡片标识不符」：ERROR，带会话标识、期望与实际标识（只进日志，不上线）。"""
    caplog.set_level(logging.ERROR, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory(agent_id="other-agent"))

    with pytest.raises(TaskAgentRejected):
        await handler.prepare_task(_request())

    hits = _records(caplog, logging.ERROR, "secret-conv-id")
    assert hits, f"卡片不符应记 ERROR：{[r.getMessage() for r in caplog.records]}"
    text = hits[0].getMessage()
    assert "agent-1" in text and "other-agent" in text, f"期望与实际都要进日志：{text}"


@pytest.mark.asyncio
async def test_f46_destroy_success_logs_debug_with_cost_and_failure_logs_warning_with_type_name(
    caplog,
):
    """F46「销毁成功／失败」由**管理器**记：成功 DEBUG（会话、耗时毫秒），失败 WARNING（会话、类型名）。

    失败那条**不含异常消息**：`destroy-failed` 这个文本只存在于异常里，日志里出现它就是泄露。
    """
    caplog.set_level(logging.DEBUG, logger=_MANAGER_LOGGER)
    ok_handler = _handler(_Factory())
    token = await ok_handler.prepare_task(_request())
    await ok_handler.complete_task(token)

    assert _records(caplog, logging.DEBUG, "secret-conv-id"), "销毁成功应记 DEBUG 且带会话标识"
    assert any(
        "ms" in record.getMessage() for record in _records(caplog, logging.DEBUG, "secret-conv-id")
    ), "销毁成功的 DEBUG 必须带耗时毫秒"

    caplog.clear()
    bad_handler = _handler(_Factory(destroy_raises=RuntimeError("destroy-failed")))
    token = await bad_handler.prepare_task(_request())
    await bad_handler.complete_task(token)

    hits = _records(caplog, logging.WARNING, "secret-conv-id")
    assert hits, f"销毁失败应记 WARNING：{[r.getMessage() for r in caplog.records]}"
    assert any("RuntimeError" in record.getMessage() for record in hits), "失败那条要记异常类型名"
    for record in caplog.records:
        assert "destroy-failed" not in record.getMessage()
        assert "destroy-failed" not in "".join(traceback_text(record)), (
            "销毁失败的日志不得带异常消息，只记类型名"
        )


@pytest.mark.asyncio
async def test_f46_callback_cleanup_failure_logs_warning_with_conversation_and_type_name(caplog):
    """F46「回调登记清理失败」：WARNING，带会话标识与异常类型名，且不含异常消息。

    **为什么清理失败必须留痕**：清理失败的唯一后果是回调登记残留（对象已销毁，登记还在），
    那是下一次同会话请求才会暴露的污染——没有这条日志就无从归因。

    **能红的改法**：把 `clear()` 的异常吞掉不记日志；或把异常消息（`cleanup-failed`）打进日志。
    """
    caplog.set_level(logging.WARNING, logger=_HANDLER_LOGGER)

    class _BrokenManager:
        @staticmethod
        def clear() -> None:
            raise RuntimeError("cleanup-failed")

    class _BadAgent(_Agent):
        def __init__(self) -> None:
            super().__init__("agent-1")
            self.agent_callback_manager = _BrokenManager()

    class _BadFactory(_Factory):
        def create(self) -> object:
            return _BadAgent()

    handler = _handler(_BadFactory())
    token = await handler.prepare_task(_request())
    await handler.complete_task(token)

    hits = _records(caplog, logging.WARNING, "secret-conv-id")
    assert hits, f"清理失败应记 WARNING 且带会话标识：{[r.getMessage() for r in caplog.records]}"
    assert any("RuntimeError" in record.getMessage() for record in hits), "要记异常类型名"
    for record in caplog.records:
        assert "cleanup-failed" not in record.getMessage()
        assert "cleanup-failed" not in "".join(traceback_text(record)), (
            "清理失败的日志不得带异常消息，只记类型名"
        )


@pytest.mark.asyncio
async def test_f46_foreign_and_stale_tokens_log_warning(caplog):
    """F46「外来或陈旧令牌」：WARNING（两档都留痕，但都不改变行为）。"""
    caplog.set_level(logging.WARNING, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory())

    await handler.complete_task(object())  # 外来令牌
    assert _records(caplog, logging.WARNING), "外来令牌应记 WARNING"

    caplog.clear()
    token = await handler.prepare_task(_request())
    await handler.complete_task(token)
    caplog.clear()
    await handler.complete_task(token)  # 陈旧令牌
    assert _records(caplog, logging.WARNING), "陈旧令牌应记 WARNING"


@pytest.mark.asyncio
async def test_f46_busy_from_the_manager_also_logs_warning_with_conversation(caplog):
    """F46「忙冲突」的**第二个分支**：缓存未命中、管理器里已占位（创建中或销毁中）也记 WARNING。

    **两处分支都要判**：缓存命中是「同会话已有令牌」，管理器占位是「同会话正在创建或销毁」。
    只钉前者时，把后者的日志删掉不会有任何判据转红，而线上这两种忙冲突的来源完全不同
    （一种是同一会话的第二个任务，一种是上一个对象还没收完尾）。

    **能红的改法**：删掉 `except ConversationBusyError` 分支里的那行 WARNING。
    """
    caplog.set_level(logging.WARNING, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory())

    # 绕过处理器直接占住管理器的槽位：模拟「同会话的对象正在创建/销毁」。
    held = await handler._instances.acquire("secret-conv-id")  # noqa: SLF001
    caplog.clear()

    with pytest.raises(TaskAgentRejected):
        await handler.prepare_task(_request())

    hits = _records(caplog, logging.WARNING, "secret-conv-id")
    assert hits, f"管理器忙冲突也要记 WARNING：{[r.getMessage() for r in caplog.records]}"
    await handler._instances.release("secret-conv-id", held)  # noqa: SLF001


@pytest.mark.asyncio
async def test_f46_acquired_log_renders_the_internal_per_round_key(caplog):
    """F46 补充：空会话标识的内部槽位键**不原样进日志**，渲染成 `<per-round>`。

    内部键带 NUL 前缀（`"\\x00per-round-…"`）。NUL 在部分日志管线里会截断整行，
    结果是「取到任务对象：会话=」后面什么都没有——日志点看着有，信息却没有。

    **能红的改法**：直接记 `conversation_id`（原样带 NUL）。
    """
    caplog.set_level(logging.INFO, logger=_HANDLER_LOGGER)
    handler = _handler(_Factory())

    chunks = [chunk async for chunk in handler.stream_query(_request(conversation_id=""))]
    assert [chunk.type for chunk in chunks] == []

    hits = _records(caplog, logging.INFO, "<per-round>")
    assert hits, f"空会话标识应记成可读占位：{[r.getMessage() for r in caplog.records]}"
    for record in caplog.records:
        assert "\x00" not in record.getMessage(), "内部槽位键不得原样进日志（NUL 会截断整行）"
