# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""宿主 Agent 接入参考实现：dict 事件流 → `QueryChunk`（参考实现，非交付面）。

**为什么必须入库**：真实宿主 Agent（如 agent-store 的 EDPAgent）对外只暴露
「`initialize` + 产 dict 事件流的 `agent_stream`」这一组接口，零 A2A 依赖。把这类事件流
接到 runtime 的 `AgentHandler` SPI 上，是「对外兼容」原则（对外逐字节兼容）的**唯一实际通路**。
映射只放在仓外的一次性脚本里时，帧序列差异无法区分是探针的选择还是 runtime 的行为，
真实宿主 Agent 的接入面在仓内也没有代码与验证物。

**映射逐条对齐存量 `channels/mobile_bank_channel.py::format_event`
的分支**（存量是对外兼容的真值源，不是猜测）：

| dict 事件 type | → QueryChunk | 存量对应分支 |
|---|---|---|
| `completed` | `of_completion(content)` —— 完成信号，由 channel 抑制、不出帧；正文进阻塞式答案的回落位 | `if event_type == "completed": return None` |
| `final_answer_chunk` | 走「其它一切」透传，成为终答块（`is_answer`），channel 出帧 | 兜底透传分支 |
| `failed` | `of_error(content)` —— channel 投影为 `interrupt_start(success=False, data={})` | `event_type in ("failed","input_required")` 合成分支 |
| `input_required` | `of_interrupt(content)` —— 同上，`success=True` | 同上 |
| 其它一切 | `of_event(type, content, data=剩余键)` —— **保留兄弟键** | 通用透传分支：`payload` = data 去掉 content/plugin，有嵌套 `data` 则取之 |

**关键细节（存量兜底不是空字典）**：通用透传分支里存量的 `data` 兜底是**剩余键**
（`payload = dict(data)` 去掉 `content`/`plugin` 后的余项），仅当存在嵌套 `data` 且为 dict 时
才改取嵌套值。丢掉剩余键会让 `interrupt_id` / `context` 这类关联字段在对外帧里消失，
客户端无法关联中断。

**边界**：本模块只做**事件形状的翻译**，不解释业务语义、不改事件顺序、不吞事件
（`completed` 的抑制发生在 channel 的对外投影层，领域层仍是 chunk，002 §4.1 红线）。
具体宿主 Agent 的初始化与流入口由使用方注入，本模块不 import 任何具体 Agent。沿革见台账 NAR-0293。
"""
from __future__ import annotations

import logging
from typing import Any, AsyncIterator, Awaitable, Callable, Optional

from agent_runtime.domain.aggregate import aggregate_stream
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.handler import AgentHandler

_logger = logging.getLogger(__name__)

#: 完成信号：对外不出帧（存量 `format_event` 的 `completed → return None`）。宿主输入侧的
#: 事件名与领域层的完成事件名同为 `completed`，从领域层取、不各自写死（Feat-Func-002b §4.4.3）。
EVENT_COMPLETED = QueryChunk.EVENT_COMPLETED
#: 合成 interrupt_start 的两个来源（存量同一分支，data 恒 {}）
EVENT_FAILED = "failed"
EVENT_INPUT_REQUIRED = "input_required"

#: 事件流工厂：给 (query, conversation_id, metadata) 产 dict 事件流
StreamFactory = Callable[..., AsyncIterator[dict]]
#: 可选的初始化钩子（宿主 Agent 的一次性 initialize）
InitHook = Optional[Callable[[], Awaitable[None]]]


def map_dict_event(event: Any) -> Optional[QueryChunk]:
    """dict 事件 → `QueryChunk`；无 type / data 非 dict → ``None``（显式过滤）。

    过滤而非兜底：存量 `format_event` 对 `not event_type or not isinstance(data, dict)`
    同样 `return None` 并记 CHANNEL_FORMAT_SKIP，此处保持一致。
    """
    if not isinstance(event, dict):
        return None
    event_type = str(event.get("type") or "")
    data = event.get("data")
    if not event_type or not isinstance(data, dict):
        if event_type:
            _logger.warning("宿主事件缺少 dict data，已过滤：type=%s", event_type)
        return None

    rest = dict(data)
    content = str(rest.pop("content", "") or "")
    plugin = str(rest.pop("plugin", "") or "")
    nested = rest.pop("data", None)
    # 存量兜底 = 剩余键（不是空字典）；有嵌套 data 且为 dict 才改取嵌套值
    payload = nested if isinstance(nested, dict) else rest

    if event_type == EVENT_COMPLETED:
        # 完成信号：领域层仍是内容帧（002 §4.1），对外抑制在 channel 投影层完成
        return QueryChunk.of_completion(content)
    if event_type == EVENT_FAILED:
        return QueryChunk.of_error(content)
    if event_type == EVENT_INPUT_REQUIRED:
        return QueryChunk.of_interrupt(content=content)
    return QueryChunk.of_event(event_type, content=content, data=payload or None, plugin=plugin)


class DictEventStreamHandler(AgentHandler):
    """把宿主 Agent 的 dict 事件流接上 `AgentHandler` SPI 的参考实现。

    `stream_factory` 与可选 `init_hook` 由使用方注入——本类不知道也不 import 具体 Agent，
    故可在裸环境测试，且换宿主 Agent 不改本类。
    """

    def __init__(
        self,
        *,
        agent_id: str,
        stream_factory: StreamFactory,
        init_hook: InitHook = None,
        priority: int = 0,
    ) -> None:
        self.agent_id = agent_id
        self.priority = priority
        self._stream_factory = stream_factory
        self._init_hook = init_hook
        self._started = False

    def is_healthy(self) -> bool:
        return self._started

    async def start(self) -> None:
        if self._init_hook is not None:
            await self._init_hook()
        self._started = True
        _logger.info("宿主 Agent 就绪：agent_id=%s", self.agent_id)

    async def stop(self) -> None:
        self._started = False

    async def clear_session(self, conversation_id: str) -> None:
        """会话态归宿主 Agent 自治（框架 checkpoint 归框架，overview §2.3），runtime 不越权。"""
        return None

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        """驱动宿主事件流并逐事件翻译。**不改顺序、不合并、不缓存**。

        续接不新增 SPI：`is_resume` 时以用户补充文本作本轮 query，宿主 Agent
        依 conversation_id 自行从其 checkpoint 恢复——与存量「同 conv_id 再发一次」同构。
        """
        query = request.resume_user_supplement if request.is_resume else request.last_user_query()
        stream = self._stream_factory(
            query=query,
            conversation_id=request.conversation_id,
            metadata=dict(request.metadata or {}),
        )
        async for event in stream:
            chunk = map_dict_event(event)
            if chunk is not None:
                yield chunk

    async def query(self, request: ServeRequest) -> QueryResponse:
        """阻塞路径：drain 自身流（与流式共享同一执行路径，FEAT-001 §2.4）。

        **聚合规则用领域层共用的那一份**（`domain/aggregate.py`）：只取终答时，
        遇到只发增量不发终答的宿主 Agent 会**恒返回空答案**。沿革见台账 NAR-0294。
        """
        answer = await aggregate_stream(self.stream_query(request))
        return QueryResponse(result=answer, conversation_id=request.conversation_id)
