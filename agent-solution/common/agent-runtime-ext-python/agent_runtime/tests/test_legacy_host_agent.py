# coding: utf-8
# pylint: disable=protected-access
"""存量方式装载宿主 Agent 的判据（`legacy_compat/host_agent.py`、`legacy_compat/host.py`）。

## 它守什么

存量把宿主 Agent 接进服务靠三处硬编码：启动钩子调 `initialize()`、执行器惰性导入
`agents.EDPAgent.agent_stream`、每次请求以 `(query, conv_id, cascade_result, context)` 调它。
本版的胶水必须在**同一导入名、同一实参面、同一启动时机**上与之等价，否则升级方
把代码放在原位、只改启动命令，起来的却不是他的 Agent。

三条最要紧的：实参面逐字（`conv_id` 不是 `conversation_id`、`context.body` 是原始请求体、
`is_sub_agent` 由子任务路径决定）；`initialize` 真的在处理器启动阶段被调且只调一次；
`RUNTIME_BACKEND` 有值时不装载宿主 Agent——这是部署级验证在无宿主 Agent 环境里的口子。

全部经**公开入口**驱动（`build_legacy_agent_handler` → 处理器 → `stream_query`），
不从内部构造；宿主 Agent 用可记录实参的替身，替身只替最外层的 Agent 本身。
"""

from __future__ import annotations

import sys
import types
from typing import Any

import pytest

from agent_runtime.bootstrap.legacy_compat import entrypoint, host, host_agent
from agent_runtime.domain.context import ServeRequest


class _RecordingAgent:
    """记录每次 `agent_stream` 实参、按存量形态产 dict 事件的宿主 Agent 替身。"""

    def __init__(self) -> None:
        self.init_calls = 0
        self.stream_calls: list[dict[str, Any]] = []

    async def initialize(self) -> None:
        """存量约定的一次性初始化。"""
        self.init_calls += 1

    async def agent_stream(self, **kwargs: Any):
        """存量约定的事件流入口：记实参、产两帧。"""
        self.stream_calls.append(kwargs)
        yield {"type": "thought", "data": {"content": "想一想"}}
        yield {"type": "final_answer_chunk", "data": {"content": "答复"}}


def _module_with(agent: Any) -> types.ModuleType:
    module: Any = types.ModuleType("agents.EDPAgent")
    module.initialize = agent.initialize
    module.agent_stream = agent.agent_stream
    return module


def _importer_returning(module: Any):
    def importer(name: str) -> Any:
        assert name == "agents.EDPAgent", name
        return module

    return importer


# ── 实参面 ─────────────────────────────────────────────────────


def test_legacy_stream_kwargs_match_the_legacy_executor_call() -> None:
    """派生出的实参与存量执行器逐字相同：`conv_id`、`cascade_result=None`、`context.body`／`is_sub_agent`。"""
    kwargs = host_agent.legacy_stream_kwargs(
        query="查余额",
        conversation_id="conv-1",
        metadata={
            ServeRequest.REQUEST_BODY_META_KEY: {
                "input": {"query": "查余额"},
                "custom_data": {"k": 1},
            },
            ServeRequest.SUB_TASK_PATH_META_KEY: ["root", "child"],
        },
    )
    assert kwargs == {
        "query": "查余额",
        "conv_id": "conv-1",
        "cascade_result": None,
        "context": {
            "body": {"input": {"query": "查余额"}, "custom_data": {"k": 1}},
            "is_sub_agent": True,
        },
    }


def test_first_hop_without_body_is_not_a_sub_agent_and_gets_an_empty_body() -> None:
    """首跳、无原始请求体：`is_sub_agent` 为假、`body` 为空映射，不阻断。"""
    kwargs = host_agent.legacy_stream_kwargs(query="q", conversation_id="c", metadata={})
    assert kwargs["context"] == {"body": {}, "is_sub_agent": False}


async def test_handler_drives_the_legacy_agent_with_request_derived_arguments() -> None:
    """经公开入口：REST 入站的原始请求体与子任务路径到达宿主 Agent 的实参。"""
    agent = _RecordingAgent()
    handler = host_agent.build_legacy_agent_handler(
        agent_id="edp_agent", importer=_importer_returning(_module_with(agent))
    )
    request = ServeRequest.of_text(
        "查余额",
        conversation_id="conv-9",
        metadata={
            ServeRequest.REQUEST_BODY_META_KEY: {"stream": False, "input": {"query": "查余额"}}
        },
    )
    chunks = [c async for c in handler.stream_query(request)]
    assert len(chunks) == 2 and chunks[-1].is_answer
    assert agent.stream_calls == [
        {
            "query": "查余额",
            "conv_id": "conv-9",
            "cascade_result": None,
            "context": {
                "body": {"stream": False, "input": {"query": "查余额"}},
                "is_sub_agent": False,
            },
        }
    ]


async def test_resume_sends_the_user_supplement_on_the_same_conversation() -> None:
    """续接不新增实参：同会话再发一条，宿主 Agent 依会话标识自行恢复（与存量同构）。"""
    agent = _RecordingAgent()
    handler = host_agent.build_legacy_agent_handler(
        agent_id="edp_agent", importer=_importer_returning(_module_with(agent))
    )
    base = ServeRequest.of_text("首问", conversation_id="conv-r")
    resumed = base.for_resume(user_supplement="补充的答案", keyed_results={})
    _ = [c async for c in handler.stream_query(resumed)]
    assert agent.stream_calls[0]["query"] == "补充的答案"
    assert agent.stream_calls[0]["conv_id"] == "conv-r"


# ── 启动时机 ────────────────────────────────────────────────────


async def test_initialize_runs_once_at_handler_start_and_not_before() -> None:
    """`initialize` 在处理器 `start()` 时调且只调一次——装出处理器不算启动。"""
    agent = _RecordingAgent()
    handler = host_agent.build_legacy_agent_handler(
        agent_id="edp_agent", importer=_importer_returning(_module_with(agent))
    )
    assert agent.init_calls == 0
    assert handler.is_healthy() is False
    await handler.start()
    assert agent.init_calls == 1
    assert handler.is_healthy() is True


# ── 装载失败的报错 ──────────────────────────────────────────────


def test_missing_module_error_names_the_layout_and_the_override_variable() -> None:
    """导入失败的报错指出存量落位与覆盖变量——让人在对的地方找。"""

    def importer(name: str) -> Any:
        raise ImportError(f"No module named {name!r}")

    with pytest.raises(ImportError) as exc:
        host_agent.resolve_legacy_agent("agents.EDPAgent", importer=importer)
    text = str(exc.value)
    assert "applications/a2a_service/agents/EDPAgent" in text
    assert host_agent.LEGACY_AGENT_MODULE_ENV in text


def test_module_without_the_two_legacy_names_is_refused() -> None:
    """缺 `agent_stream` 的包不是存量约定的形态，装载即拒绝并点名缺的名字。"""
    module: Any = types.ModuleType("agents.EDPAgent")
    module.initialize = _RecordingAgent().initialize
    with pytest.raises(AttributeError) as exc:
        host_agent.resolve_legacy_agent("agents.EDPAgent", importer=lambda _name: module)
    assert "agent_stream" in str(exc.value)


def test_module_name_comes_from_the_override_variable() -> None:
    """导入名默认与存量相同，可由覆盖变量改。"""
    assert host_agent.legacy_agent_module_name({}) == "agents.EDPAgent"
    assert (
        host_agent.legacy_agent_module_name({host_agent.LEGACY_AGENT_MODULE_ENV: "my.agent"})
        == "my.agent"
    )


# ── 存量宿主的选择 ──────────────────────────────────────────────


def test_builtin_backend_when_runtime_backend_is_set() -> None:
    """`RUNTIME_BACKEND` 有值 → 不装载宿主 Agent（返回空，交回参考宿主）。"""
    assert host.build_handler({"RUNTIME_BACKEND": "fixture"}, default_agent_id="x") is None
    assert host.build_handler({"RUNTIME_BACKEND": "agentcore"}, default_agent_id="x") is None


def test_legacy_agent_when_runtime_backend_is_unset(monkeypatch: pytest.MonkeyPatch) -> None:
    """未设 `RUNTIME_BACKEND` → 按存量导入名装载，身份取 `DPA_AGENT_ID`。"""
    agent = _RecordingAgent()
    monkeypatch.setitem(sys.modules, "agents.EDPAgent", _module_with(agent))
    handler = host.build_handler(
        {"DPA_AGENT_ID": "edp_agent"}, default_agent_id="mobile_bank_agent"
    )
    assert handler is not None
    assert handler.agent_id == "edp_agent"


def test_agent_id_falls_back_to_the_reference_host_identity(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """未设 `DPA_AGENT_ID` 时沿用参考宿主的身份。"""
    monkeypatch.setitem(sys.modules, "agents.EDPAgent", _module_with(_RecordingAgent()))
    handler = host.build_handler({}, default_agent_id="mobile_bank_agent")
    assert handler is not None and handler.agent_id == "mobile_bank_agent"


def test_the_compat_entrypoint_defaults_to_the_legacy_host() -> None:
    """兼容入口的默认工厂就是本宿主——升级方只改启动命令那一行就起到它。"""
    assert entrypoint.DEFAULT_APP_FACTORY == "agent_runtime.bootstrap.legacy_compat.host:create_app"
    assert entrypoint._resolve_factory(entrypoint.DEFAULT_APP_FACTORY) is host.create_app
