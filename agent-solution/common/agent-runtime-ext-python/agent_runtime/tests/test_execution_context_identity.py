# coding: utf-8

"""执行上下文身份四项的传递（权威 `FEAT-002:35` MUST）。

## 判什么

MUST 要求 adapter 消费 `tenantId`、`userId`、`conversationId`、`spaceId` 等字段。
此前**三项从未离开过 runtime**：消息、空间、租户既不进执行入参、也不进执行环境，
框架侧与集成方组件都取不到它们。租户缺失直接影响需要隔离的场景。

## 落点为什么是执行环境而不是执行入参

查证本框架源码：执行链路只读 `query`／`conversation_id`／`user_id`；空间标识**零取用**，
租户标识只出现在与 agent 执行无关的模块。写进执行入参是死键。

执行环境不同——框架把它当作**存在会话上的不透明字典**（只提供存取、不解释内容），
集成方的工作流节点与自定义组件可从中取用。那是本侧有效的落点。

## 期望值来源

权威 `FEAT-002:35` 的 MUST 列表，与对标 `JiuwenCoreAgentHandler.requestEnvs`
的形态（四项身份、非空白才写）。**不由被测代码推出**。

## 怎样才会失败

- 任一项不写入 → 对应那条转红
- 空白值也写键 → 空白那条转红
- 部署配置覆盖请求身份 → 两层合成那条转红
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")

from agent_runtime.adapters.outbound.agentcore.handler import (  # noqa: E402
    ReActAgentHandler,
)
from agent_runtime.domain.context import ServeRequest  # noqa: E402


class _Runner:
    """记录执行入口收到的 kwargs。"""

    def __init__(self) -> None:
        self.kwargs: dict = {}
        self.inputs: dict = {}

    def run_agent_streaming(self, agent_id, inputs, **kwargs):  # noqa: ANN001,ANN201
        self.inputs = inputs
        self.kwargs = kwargs

        async def _gen():
            return
            yield

        return _gen()


def _drive(request: ServeRequest, *, envs: dict | None = None) -> _Runner:
    runner = _Runner()
    handler = ReActAgentHandler("agent-x", runner, envs=envs)

    async def _run():
        async for _ in handler.stream_query(request):
            pass

    asyncio.run(_run())
    return runner


def _full_request() -> ServeRequest:
    # 经构造参数给全四项——请求对象是冻结的，构造后不可改；
    # 这也正是它该有的形态：身份在入口填充一次，之后不被任何人改写。
    return ServeRequest.of_text(
        "你好",
        conversation_id="conv-1",
        user_id="u1",
        tenant_id="tn-1",
        space_id="sp-1",
    )


# ── 四项身份进入执行环境 ─────────────────────────────────────


@pytest.mark.parametrize(
    "key,expected",
    [
        ("conversation_id", "conv-1"),
        ("user_id", "u1"),
        ("space_id", "sp-1"),
        ("tenant_id", "tn-1"),
    ],
)
def test_identity_reaches_execution_env(key: str, expected: str) -> None:
    """四项身份逐项写入执行环境。

    期望值来源：权威 `FEAT-002:35` 的 MUST 列表与对标 `requestEnvs` 的形态。

    **这条判据能失败**：任一项不写入，对应参数化用例立刻转红。
    """
    runner = _drive(_full_request())
    envs = runner.kwargs.get("envs", {})

    assert envs.get(key) == expected, (
        f"身份 {key} 未进入执行环境（实得 {envs!r}）——集成方组件取不到它"
    )


def test_tenant_absence_is_visible_not_silently_empty() -> None:
    """未提供租户时**不写这个键**，而不是写空串。

    写空串等于断言「这个请求没有租户」，取用方会据此走无租户分支；
    键不存在则表达「调用方没提供」，取用方可自行决定拒绝还是降级。
    两者对需要隔离的场景是完全不同的信号。

    **这条判据能失败**：改为无条件写入立刻转红。
    """
    request = ServeRequest.of_text("你好", conversation_id="conv-1")
    envs = _drive(request).kwargs.get("envs", {})

    assert "tenant_id" not in envs, f"未提供租户却写了键：{envs!r}"


@pytest.mark.parametrize("blank", ["   ", "\t"], ids=["空格", "制表符"])
def test_blank_identity_is_not_written(blank: str) -> None:
    """纯空白的身份值同样不写键。

    空白值通过了「非空」判断却不承载任何身份，写进去会让取用方拿到一个
    看似有效的空白租户。对标同样只写非空白值。
    """
    request = ServeRequest.of_text("你好", conversation_id="conv-1", tenant_id=blank)
    envs = _drive(request).kwargs.get("envs", {})

    assert "tenant_id" not in envs, f"空白租户被写入：{envs!r}"


# ── 两层合成 ─────────────────────────────────────────────────


def test_deployment_envs_and_request_identity_coexist() -> None:
    """部署配置与请求身份**并存**，互不吞掉。

    部署层承载超时一类的配置，请求层承载身份。此前执行环境只有部署层，
    加入请求层时若直接替换，部署配置会丢失。
    """
    runner = _drive(_full_request(), envs={"_execute_timeout": 120})
    envs = runner.kwargs.get("envs", {})

    assert envs.get("_execute_timeout") == 120, "部署配置被请求身份吞掉"
    assert envs.get("tenant_id") == "tn-1", "请求身份未写入"


def test_request_identity_wins_over_deployment_config() -> None:
    """同键时**请求层胜**。

    身份是本次请求的事实，部署配置不该改写它。两层的键实际不重叠，
    这条锁的是合并方向——反了会让所有请求共享部署配置里那个固定身份。

    **这条判据能失败**：调换合并顺序立刻转红。
    """
    runner = _drive(_full_request(), envs={"tenant_id": "部署配置里的固定租户"})
    envs = runner.kwargs.get("envs", {})

    assert envs.get("tenant_id") == "tn-1", (
        f"部署配置覆盖了请求租户（实得 {envs.get('tenant_id')!r}）——"
        "所有请求会共享同一个固定身份"
    )


def test_deployment_config_alone_still_works() -> None:
    """只有部署配置、请求无身份时，执行环境仍只带部署配置。

    锁住向后兼容：加入请求层不改变原有的部署配置传递。
    """
    request = ServeRequest.of_text("你好")
    envs = _drive(request, envs={"_execute_timeout": 60}).kwargs.get("envs", {})

    assert envs == {"_execute_timeout": 60}, f"实得 {envs!r}"


# ── 执行入参只写框架真读的键 ─────────────────────────────────


def test_inputs_carry_only_keys_the_framework_reads() -> None:
    """执行入参**不写框架不读的键**。

    查证本框架源码：执行链路只读 `query`／`conversation_id`／`user_id`。
    空间与租户写进去是死键——不产生效果，却会让读代码的人以为身份已经生效。
    与对标的这处差异源于两侧框架实现不同，已在详设登记。

    **这条判据能失败**：把空间或租户塞回执行入参立刻转红。
    """
    inputs = _drive(_full_request()).inputs

    assert set(inputs) == {"query", "conversation_id", "user_id"}, (
        f"执行入参含框架不读的键：{sorted(set(inputs) - {'query', 'conversation_id', 'user_id'})}"
    )
