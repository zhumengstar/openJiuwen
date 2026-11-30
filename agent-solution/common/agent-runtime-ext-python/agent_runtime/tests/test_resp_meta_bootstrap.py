# coding: utf-8
# pylint: disable=protected-access,add-staticmethod-or-classmethod-decorator  # 测试要读装配后的内部提供者接线

"""装配入口判据（Feat-Func-001b §6.3）：提供者优先级、探测注入、钩子装配期核对、REST-only 警告。

## 权威依据

- 用例 46：配置路径——`extensions.response_metadata_provider.impl`（嵌套形态 `openjiuwen:/service:`
  之下，字段路径）指向已注册名 →
  处理器收到提供者（走 `resolve_extension` 生产调用，发现器接缝用替换 `_raw_entry_points`
  构造）；未知名 → 装配失败、不回退；无该段 → 休眠。
- 用例 52：钩子装配期核对——`on_session_ready` 少一个参数 → 装配期失败（ContractViolation）；
  方法名拼错 → 装配成功但信息级日志写明两个钩子均未被识别；正确 → 已识别。
- 用例 37：提供者与 REST 并存——REST-only 应用配置键非空 → 装配期警告「本应用没有 A2A 入口」
  且**不注入**（判据：配置键非空即警告，直读配置键、不解析）。

装配层判据：注入经 `getattr(handler, "set_response_metadata_provider", None)` 探测；处理器无
注入口时警告不抛。需 a2a-sdk + fastapi，裸环境自动跳。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a")
pytest.importorskip("fastapi")

from agent_runtime.adapters.outbound.agentcore.handler import ReActAgentHandler  # noqa: E402
from agent_runtime.bootstrap.rest_app import create_rest_app  # noqa: E402
from agent_runtime.tests.doubles import ScriptedRunner


def _handler():
    return ReActAgentHandler("agent-x", ScriptedRunner([None]))


def test_rest_only_warns_and_does_not_inject(caplog):
    # 用例 37：REST-only 应用配置键非空 → 警告、不注入（直读配置键、不解析）
    import logging

    class _FakeSection:
        impl = "my_provider"

    class _FakeConfig:
        extensions = {"response_metadata_provider": _FakeSection()}

    h = _handler()
    with caplog.at_level(logging.WARNING):
        create_rest_app(h, config=_FakeConfig())
    assert h._resp_meta_provider is None, "REST-only 不得注入提供者"
    messages = " ".join(r.message for r in caplog.records)
    assert "没有 A2A 入口" in messages, messages


def test_rest_no_config_key_no_warning(caplog):
    # 配置键为空 → 不警告
    import logging

    h = _handler()
    with caplog.at_level(logging.WARNING):
        create_rest_app(h, config=None)
    messages = " ".join(r.message for r in caplog.records)
    assert "没有 A2A 入口" not in messages, messages


@pytest.mark.anyio
async def test_deferred_remote_caller_get_task_payload_forwarding():
    """A2：_DeferredRemoteCaller 转发 get_task_payload 到绑定件。"""
    from agent_runtime.bootstrap.remote_wiring import (
        RemoteWiringNotInitialized,
        _DeferredRemoteCaller,
    )

    calls = []

    class _FakeCoordinator:
        async def get_task_payload(self, agent_id, task_id):
            calls.append((agent_id, task_id))
            return {"result": {"task": {"id": task_id}}}

    deferred = _DeferredRemoteCaller()

    # 未绑定：抛 RemoteWiringNotInitialized
    with pytest.raises(RemoteWiringNotInitialized):
        await deferred.get_task_payload("a1", "t1")

    # 绑定后：转发
    deferred.bind(_FakeCoordinator())
    result = await deferred.get_task_payload("agent-target", "t-remote")
    assert result == {"result": {"task": {"id": "t-remote"}}}
    assert calls == [("agent-target", "t-remote")]
