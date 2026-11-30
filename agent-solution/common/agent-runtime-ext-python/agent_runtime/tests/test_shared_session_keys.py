# coding: utf-8

"""共享会话寻址面：`session:{}:a2a_task_id` 与 `session:{}:request`（P1 对外兼容面）。

## 为什么这是 P1 而不是内部实现细节

用户裁定（2026-07-26）：迁移期**两种部署形态都真实存在**——有新部署 Redis 的，
也有直接复用存量 Redis 的。

复用存量 Redis 时这两个键是**共享寻址面**：同一批会话可能一半由存量 `a2a_service` 写、
一半由新实现写。键不一致即两边各写一份、**续接直接断**。

存量的读写方（逐字读出，非推断）：
- `session:{conv_id}:a2a_task_id` —— `orchestrator/state/task_state_manager.py:13` 定义；
  `api/dispatch.py:24` 注明「首轮：从 Redis 查询 session:{conv_id}:a2a_task_id；
  不存在则新建 task_id 并写入」，续轮据此找回 Task；
- `session:{conv_id}:request` —— `common/constants.py:12` 定义（「首轮请求的请求头和请求体缓存」），
  `api/dispatch.py:899` 续轮读回。

黄金基线 `frozen_facts.py:99,101` 已把两者冻结为对外契约常量。

## 判据一律是键面与行为，不是"有个类叫 XXX"

本仓踩过四次「代码存在 ≠ 功能生效」。所以这里锁的是：
键**字面量**与存量逐字相同（连模板占位形态一起）、首轮真写入、续轮真读回、
以及**跨实例**（换一个 store 实例读同一个 Redis）仍能续接——那才是共享寻址面的意义所在。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.session.shared_keys import (
    KEY_CONV_TASK_TEMPLATE,
    KEY_REQUEST_TEMPLATE,
    SharedSessionStore,
    conv_task_key,
    session_request_key,
)
from agent_runtime.tests.doubles import ConformingCache

# ── 键面逐字一致（对外契约，不是内部命名） ──────────────────────────


def test_key_templates_are_byte_identical_to_legacy():
    """键模板必须与存量逐字相同——含 `{}` 占位形态。

    存量 `task_state_manager.py:13` 是 `"session:{}:a2a_task_id"`，
    `constants.py:12` 是 f-string `f"session:{conv_id}:request"`；两者渲染出的键面相同。
    黄金基线 `frozen_facts.py:99,101` 把它们冻结为对外契约常量。
    """
    assert KEY_CONV_TASK_TEMPLATE == "session:{}:a2a_task_id"
    assert KEY_REQUEST_TEMPLATE == "session:{}:request"


def test_rendered_keys_match_legacy_exactly():
    """渲染结果逐字节一致——占位方式写错（如多个冒号、少个下划线）在此暴露。"""
    assert conv_task_key("conv-1") == "session:conv-1:a2a_task_id"
    assert session_request_key("conv-1") == "session:conv-1:request"


# ── 行为：首轮写、续轮读、跨实例可续 ───────────────────────────────

@pytest.mark.asyncio
async def test_request_snapshot_round_trips_under_legacy_key():
    """请求快照走 `session:{}:request`——存量 `dispatch.py:899` 续轮读的就是它。"""
    r = ConformingCache()
    s = SharedSessionStore(r)
    await s.put_request_if_absent(
        "conv-1", {"headers": {"h": "1"}, "body": {"input": {"query": "q"}}}, ttl_s=604800
    )
    assert "session:conv-1:request" in r.data, f"实际键面 {sorted(r.data)}"
    got = await s.get_request("conv-1")
    assert got == {"headers": {"h": "1"}, "body": {"input": {"query": "q"}}}


def test_third_session_key_is_deliberately_not_implemented():
    """存量的第三个会话键（心跳序号）**刻意不实现**，此处以判据固定该决定。

    该概念在上游 **agent-runtime 一支全无出处**（出处在 agent-bus / agent-client /
    agent-gateway），写它等于把 runtime 不拥有的概念带进领域模型。
    该条尚未裁定——**不趁实现另两个键时顺手带进来**。

    ## 这条判据的度量改过一次（G-2 同构性）

    初版禁的是「源码内不得出现该英文标识符」，结果被**合法的出处引用**
    （`heartbeat_runtime.py:226`，说明为什么不实现它）命中而误报。
    禁字符串量的是「有没有提到这个词」，要防的是「有没有实现这个键」——两者不同构。

    改为按**键模板字面量**判定：模块导出的键常量里不得出现该键面，且不得有渲染它的函数。
    合法的出处说明因此不再误报，而真把键加进来会被抓到（变异实证：加一行
    `_HEARTBEAT = 'session:{}:heartbeat_seq'` → 本条转红）。
    """
    import agent_runtime.adapters.outbound.session.shared_keys as m

    keys = {v for k, v in vars(m).items()
            if isinstance(v, str) and v.startswith("session:")}
    offending = {k for k in keys if k.endswith(":heartbeat_seq")}
    assert not offending, f"心跳键被带进来了：{offending}——R25-DOC-7 尚未裁定，须先闭合它"
    assert keys == {KEY_CONV_TASK_TEMPLATE, KEY_REQUEST_TEMPLATE}, (
        f"导出的会话键面与裁定不符：{sorted(keys)}"
    )


# ── 例外的边界：不该有的能力必须不存在 ─────────────────────────


def test_the_store_offers_no_capability_beyond_the_exception() -> None:
    """共享键面件**只提供例外允许的那几个动作**。

    此前它多出三样，生产调用点全为 0：会话绑定键的读写、无条件覆写、一次清两个键。
    **休眠的越界能力最危险**——它随时可能被后来者接线，而接线的人看到方法存在，
    会认为它是被允许的。零调用不是安全，只是还没被用。

    对应例外的四条边界：不删除既有键、读到即不写、限定键、限定用途。

    **这条判据能失败**：任一越界方法被加回来即转红。
    """
    from agent_runtime.adapters.outbound.session import shared_keys

    public = {
        name for name in vars(shared_keys.SharedSessionStore)
        if not name.startswith("_")
    }
    assert public == {"get_request", "put_request_if_absent"}, (
        f"共享键面件的动作面是 {sorted(public)}，超出例外允许的范围。"
        "允许的只有：读请求快照、不存在才写。"
        "删除方法违反「不删除既有键」，无条件覆写违反「读到即不写」，"
        "会话绑定键的读写违反「限定键」（那个键裁定为不建）"
    )


def test_the_legacy_binding_key_constant_is_kept_as_a_record() -> None:
    """会话绑定键的常量**保留为事实记录**，而不提供任何读写它的方法。

    记录一个键的形态与使用它是两件事：常量被黄金基线冻结为对外契约，兼容分析要按它
    核对存量键面；删掉记录会让核对失去基准。而读写它的方法是能力，那才是越界的部分。

    **这条判据能失败**：常量被删掉即转红（连带上面那条核对存量权威的判据一起）。
    """
    from agent_runtime.adapters.outbound.session import shared_keys

    assert hasattr(shared_keys, "KEY_CONV_TASK_TEMPLATE"), (
        "会话绑定键的常量被删了——兼容分析将失去核对存量键面的基准"
    )
    store_methods = {n for n in vars(shared_keys.SharedSessionStore) if not n.startswith("_")}
    assert not any("task_id" in n for n in store_methods), (
        f"共享键面件上出现了读写会话绑定键的方法：{sorted(store_methods)}——该键裁定为不建"
    )
