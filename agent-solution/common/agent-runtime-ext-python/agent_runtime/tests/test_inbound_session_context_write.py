# coding: utf-8

"""入站会话上下文写侧（Feat-Func-004b §2.3.1.1）。

## 判什么

南向出站报文的 `session_context` 四字段取自会话请求缓存键。该键原本只有存量在写，
纯本版部署时无人写入——南向发出的四字段恒空，下游拿不到上游原始请求。

链路有三段，断任一段都表现为「南向四字段为空」而**不报错**：

| 段 | 断掉的后果 |
|---|---|
| 入站取值 | 快照字段缺失或取错 |
| 写入语义 | 覆写既有值，续轮上下文取代首轮 |
| 装配透传 | 存储件到不了写入点，等于没接 |

## 期望值来源

取值方式、生存期、读到即不写三项取自存量的两个写入点，不是本处现定。
**字段集这一项两个写入点并不相同**，见下。

## 存量的两个写入点写的键集不同，本判据锁的是 HTTP 入口那一个

- **HTTP 分发入口**（`applications/a2a_service/api/dispatch.py` 的分发函数）写**五键**：
  `headers`、`body`、`params`、`trace_id`、`agent_id`
- **A2A 执行入口**（`applications/a2a_service/orchestrator/executor.py` 的
  `_init_session_context_if_needed`）写**七键**：上列五键再加 `session_id` 与 `traceparent`

两者都是「已存在即不写」的首写者，互斥——谁先到谁的键集生效。

本判据锁的是 **REST 入口**（`agent_runtime/adapters/inbound/rest/router.py` 的
`record_inbound_request` 调用点），它对位存量的 HTTP 分发函数，故**五键相等是对的**。

**A2A 入口是另一回事**：`agent_runtime/adapters/inbound/a2a/executor.py` 的调用点
对位存量的 `_init_session_context_if_needed`，而当前两个入口共用同一个五键快照建造器，
于是 A2A 那一侧比存量少写 `session_id` 与 `traceparent`。
该缺口已登记待裁定（南向 `session_id` 的多跳语义）——**改它是对外行为改动**：
存量把最初上游的 `session_id` 原样透传过每一跳，而本版在每一跳用本跳会话标识重造。
裁定前不动，故本判据维持五键。

## 为什么字段集要判相等而非包含

存量有一处消费点专读 `agent_id`（`orchestrator/handlers/remote_agent_handler.py`
的续轮恢复路径）。少写这一项，就把「本版读不到」的单向缺口换成「存量读不到」的反向缺口。
按包含判时这种少写不会转红。
"""
from __future__ import annotations

import json

import pytest

from agent_runtime.adapters.inbound.session_context import (
    DEFAULT_REQUEST_TTL_S,
    build_snapshot,
    record_inbound_request,
    snapshot_from_session_context,
)
from agent_runtime.tests.doubles import ConformingCache

#: 存量两个写入点的字段集（相等，非包含）。
LEGACY_SNAPSHOT_FIELDS = {"headers", "trace_id", "agent_id", "params", "body"}

#: 存量两处生存期取值相同。
LEGACY_TTL_S = 1800


def _store():
    from agent_runtime.adapters.outbound.session.shared_keys import SharedSessionStore

    redis = ConformingCache()
    return SharedSessionStore(redis), redis


# ── 第一段：取值 ────────────────────────────────────────────


def test_snapshot_field_set_equals_legacy() -> None:
    """快照字段集与存量**相等**，不多不少。

    **这条判据能失败**：漏写 `agent_id` 立刻转红——存量有一处消费点专读它。
    """
    snapshot = build_snapshot(headers={"h": "1"}, params={"p": "2"}, body={"q": "x"})
    assert set(snapshot) == LEGACY_SNAPSHOT_FIELDS


def test_missing_inputs_still_emit_all_keys() -> None:
    """缺省项取空值，**不省略键**。

    省略键会让按字段集相等比对的消费方判不通过。
    """
    snapshot = build_snapshot()
    assert set(snapshot) == LEGACY_SNAPSHOT_FIELDS
    assert snapshot["headers"] == {}
    assert snapshot["params"] == {}
    assert snapshot["body"] == {}
    assert snapshot["agent_id"] == ""


def test_trace_id_is_generated_when_absent() -> None:
    """未给追踪标识时现生成——存量同样是每次写入现生成一个。"""
    assert build_snapshot()["trace_id"]
    assert build_snapshot(trace_id="t-1")["trace_id"] == "t-1"


def test_agent_id_is_carried_verbatim() -> None:
    """智能体标识原样落库，不加工。"""
    assert build_snapshot(agent_id="planner")["agent_id"] == "planner"


# ── 第二段：写入语义 ────────────────────────────────────────


@pytest.mark.anyio
async def test_first_write_lands_with_legacy_ttl() -> None:
    """首次写入落库，生存期取存量值。

    **这条判据能失败**：改生存期立刻转红。
    """
    from agent_runtime.adapters.outbound.session.shared_keys import session_request_key

    store, redis = _store()
    written = await record_inbound_request(store, "conv-1", build_snapshot(agent_id="A"))
    assert written is True
    key = session_request_key("conv-1")
    assert redis.ttls[key] == LEGACY_TTL_S == DEFAULT_REQUEST_TTL_S
    assert json.loads(redis.data[key])["agent_id"] == "A"


@pytest.mark.anyio
async def test_second_write_does_not_overwrite() -> None:
    """键已存在时**不覆写**——存量的语义是「首轮写、后续只读」。

    覆写会让续轮的上下文取代首轮的，与存量行为分叉。

    **这条判据能失败**：改用无条件写立刻转红。
    """
    from agent_runtime.adapters.outbound.session.shared_keys import session_request_key

    store, redis = _store()
    await record_inbound_request(store, "conv-1", build_snapshot(agent_id="首轮"))
    written = await record_inbound_request(store, "conv-1", build_snapshot(agent_id="续轮"))
    assert written is False
    assert json.loads(redis.data[session_request_key("conv-1")])["agent_id"] == "首轮"


@pytest.mark.anyio
async def test_write_uses_setnx_not_plain_set() -> None:
    """写入走 `SETNX`，不走无条件 `set`（根设计 §3.2 的具名读写例外）。

    存量是读、判空、再写三步，非原子；两个写者并发时后写的盖掉先写的。
    混部期是两个进程并发，比存量自身多副本并发更容易撞上。

    **这条判据能失败**：改回 `set` 立刻转红——那时 `ops` 里没有 `setnx`。
    """
    store, redis = _store()
    await record_inbound_request(store, "conv-1", build_snapshot())
    assert sum(op.startswith("setnx:") for op in redis.ops) == 1
    assert not any(op.startswith("set:") for op in redis.ops), "写侧不得用无条件写"


@pytest.mark.anyio
async def test_write_failure_does_not_raise() -> None:
    """写入失败**不抛**——该键承载的是供后续复用的上下文，不是本轮执行的输入。

    为它中断一次正常执行，是把可降级的问题升级成不可用。
    """

    class _Boom:
        """写入即抛的替身。**读方法也要有**——端口两个方法齐了才满足协议，
        少一个静态检查即拦下。此处的读方法不会被调用，返回空即可。"""

        @staticmethod
        async def get_request(conversation_id):
            return None

        @staticmethod
        async def put_request_if_absent(*a, **kw):
            raise RuntimeError("Redis 不可用")

    assert await record_inbound_request(_Boom(), "conv-1", build_snapshot()) is False


@pytest.mark.anyio
async def test_no_store_is_silently_skipped() -> None:
    """未注入存储件时静默跳过——那是「没配这个能力」，不是错误。"""
    assert await record_inbound_request(None, "conv-1", build_snapshot()) is False


@pytest.mark.anyio
async def test_empty_conversation_id_is_skipped() -> None:
    """会话标识为空时不写——键名里嵌空标识会产生一个谁也认领不到的键。"""
    store, redis = _store()
    assert await record_inbound_request(store, "", build_snapshot()) is False
    assert not any(op.startswith("setnx:") for op in redis.ops)


# ── 标准服务入口：只搬运不现造 ──────────────────────────────


def test_a2a_entry_carries_over_upstream_context() -> None:
    """报文带会话上下文时搬运其字段。"""
    snapshot = snapshot_from_session_context(
        {"headers": {"h": "1"}, "params": {"p": "2"}, "body": {"b": 3}, "trace_id": "t-1"},
        agent_id="planner",
    )
    # 报文不带该片段时该函数返回空——先断言取到了，失败信息才指向真正的原因。
    assert snapshot is not None, "未从报文片段搬运出快照"
    assert set(snapshot) == LEGACY_SNAPSHOT_FIELDS
    assert snapshot["headers"] == {"h": "1"}
    assert snapshot["trace_id"] == "t-1"
    assert snapshot["agent_id"] == "planner", "标识由调用方补，报文片段里没有它"


def test_a2a_entry_writes_nothing_without_the_fragment() -> None:
    """报文**不带**该片段时不写（§2.3.1.1「只搬运不现造」）。

    现造会把「本节点收到的 A2A 报文」当成「最初的上游请求」记下去，
    那两者不是一回事。存量在报文无该片段时同样直接返回不写。

    **这条判据能失败**：改成缺片段也造一份立刻转红。
    """
    assert snapshot_from_session_context(None) is None
    assert snapshot_from_session_context({}) is None
    assert snapshot_from_session_context("不是映射") is None


# ── 第三段：装配透传 ────────────────────────────────────────


def test_rest_factory_passes_store_through() -> None:
    """REST 组合根把存储件透传到路由。

    **这条判据能失败**：工厂漏传时转红——本项目实证过同类漏接
    （生命周期配置项只在编排器支持、工厂不传，配置到不了消费方）。
    """
    import inspect

    from agent_runtime.bootstrap.rest_app import create_rest_app

    assert "session_store" in inspect.signature(create_rest_app).parameters
    src = inspect.getsource(create_rest_app)
    assert "session_store=session_store" in src, "工厂须把存储件透传给路由构造"


def test_a2a_factory_passes_store_and_identity_through() -> None:
    """标准服务入口的组合根把存储件与服务身份都透传到执行器。

    **身份也要透传**：存量写该键时 `agent_id` 取自本进程的服务身份配置，
    报文片段里没有它。只传存储件不传身份，写出的快照该字段恒空。
    """
    import inspect

    from agent_runtime.bootstrap.a2a_app import create_a2a_app

    assert "session_store" in inspect.signature(create_a2a_app).parameters
    src = inspect.getsource(create_a2a_app)
    assert "session_store=session_store" in src
    assert "agent_id=name" in src, "服务身份须透传，否则快照的该字段恒空"


#: 存量 `_init_session_context_if_needed` 写的七键，逐字（A2A 入口对位的那一个写入点）。
LEGACY_A2A_SNAPSHOT_FIELDS = LEGACY_SNAPSHOT_FIELDS | {"session_id", "traceparent"}


@pytest.mark.xfail(
    strict=True,
    reason=(
        "已知缺口，待裁定：A2A 入口的快照比存量对位写入点少 `session_id` 与 `traceparent` 两键。"
        "存量 `orchestrator/executor.py` 的 `_init_session_context_if_needed` 写七键，"
        "而本版两个入口共用同一个五键建造器。"
        "**改它是对外行为改动**：存量把最初上游的 `session_id` 原样透传过每一跳，"
        "本版南向在每一跳用本跳会话标识重造，多跳下两者取值不同。"
        "裁定之前不改，故本条以 strict xfail 入库——让缺口每次跑判据都露面，"
        "而不是只躺在台账的待办清单里。"
    ),
)
def test_the_a2a_entry_snapshot_carries_what_the_legacy_writer_carries() -> None:
    """**A2A 入口的快照键集要与存量对位写入点相等**。

    REST 入口对位存量的 HTTP 分发函数（五键，由本文件其余判据锁定），
    A2A 入口对位 `_init_session_context_if_needed`（七键）——**两个入口对位两个不同的写入点**，
    而当前实现让它们共用同一个建造器。

    上游确实把这两键发了过来：本版自己的南向出站报文就带七键
    （`agent_runtime/adapters/outbound/remote/member_caller.py`），
    存量的 `_drive_sub_agent` 同样带七键。**丢是丢在入站落盘这一步。**
    """
    incoming = {
        "headers": {"x-user-id": "u-1"},
        "params": {"a": "1"},
        "body": {"q": "hi"},
        "trace_id": "t-1",
        "session_id": "上游最初的会话标识",
        "traceparent": "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
    }
    snapshot = snapshot_from_session_context(incoming, agent_id="A")
    assert snapshot is not None
    assert set(snapshot) == LEGACY_A2A_SNAPSHOT_FIELDS, (
        f"A2A 入口快照键集与存量对位写入点不等，实收 {sorted(snapshot)}——"
        f"少的是 {sorted(LEGACY_A2A_SNAPSHOT_FIELDS - set(snapshot))}"
    )
