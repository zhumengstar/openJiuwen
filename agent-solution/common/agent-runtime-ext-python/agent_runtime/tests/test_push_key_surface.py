# coding: utf-8

"""回调相关键面的三条约束（Feat-Func-001b §12.2.1 原登记为待建）。

## 三条各锁什么

| 条目 | 不锁的后果 |
|---|---|
| 键为纯新增前缀 | 与存量键碰撞时两侧互相覆盖，表现为回调随机丢失 |
| 键一律带过期 | 判重记录永久堆积，内存按通知量线性增长且不回落 |
| 条件写入原子 | 判重退化为「读—判—写」三步，并发重试下同一通知被回灌多次 |

## 为什么前缀必须是 `a2a:`

数据架构视图定「键命名空间按属主」：runtime 自己的键用该前缀，业务方的键由其自行定义。
属主可辨是键空间隔离的前提——共用一个宽泛前缀就无从按属主清理或迁移。

**本判据抓到过一次不一致**：实现曾用 `runtime:` 前缀，与该规定及详设 §5 的键面表均不符。

「键为纯新增前缀」里要读存量源码的那一半（存量里零命中）在 `test_push_key_surface_vs_legacy.py`——
它要存量真值，存量不可得时整份跳过；本文件其余各条不读存量，任何环境都判（2026-09-24 拆开）。
"""
from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.inbound.a2a.push_receiver import (
    DEFAULT_DEDUPE_KEY_PREFIX,
    DEFAULT_DEDUPE_TTL_S,
    PushCallbackReceiver,
)
from agent_runtime.tests.doubles import AllowAllAuthorizer


def test_dedupe_prefix_is_owned_by_runtime_namespace():
    """判重键前缀落在 runtime 的命名空间下。

    **这条判据能失败**：前缀改回 `runtime:` 或任何非该命名空间的值即转红。
    """
    assert DEFAULT_DEDUPE_KEY_PREFIX.startswith("a2a:"), (
        f"runtime 自己的键须用 a2a: 前缀，实得 {DEFAULT_DEDUPE_KEY_PREFIX!r}"
    )


class _RecordingCache:
    """记录每次写入的键与存活期，供两条判据检查。

    `setnx` 按真实语义——键在即不写、返回假。替身在这一点上偷懒的话，
    「条件写入」那条就验不到。
    """

    def __init__(self) -> None:
        self.data: dict[str, bytes] = {}
        self.writes: list[tuple[str, object]] = []
        self.plain_set_calls = 0

    async def setnx(self, key: str, value, *, ttl_s=None) -> bool:
        self.writes.append((key, ttl_s))
        if key in self.data:
            return False
        self.data[key] = value
        return True

    async def set(self, key: str, value, *, ttl_s=None) -> None:
        self.plain_set_calls += 1
        self.writes.append((key, ttl_s))
        self.data[key] = value

    async def get(self, key: str):
        return self.data.get(key)

    async def delete(self, key: str) -> None:
        self.data.pop(key, None)


class _Orchestrator:
    """编排入口替身。**两项都要有**——回灌契约含能力标志与回灌方法两项，
    缺任一项接收器都判「不满足契约」并如实报未回灌。"""

    def __init__(self) -> None:
        self.accepted = 0
        self.can_backfill_callback = True

    async def accept_push_callback(self, task_id: str, payload: dict) -> bool:
        self.accepted += 1
        return True


def _receiver(cache, orchestrator=None):
    return PushCallbackReceiver(
        orchestrator or _Orchestrator(), cache, authorizer=AllowAllAuthorizer()
    )


def _payload(notification_id: str):
    """产出 (headers, body) —— 与接收方法的参数序一致。"""
    return (
        {"X-A2A-Notification-Id": notification_id},
        {"taskId": "t-1", "status": {"state": "TASK_STATE_COMPLETED"}},
    )


@pytest.mark.anyio
async def test_every_write_carries_expiry():
    """判重键的每一次写入都带存活期，无一例外。

    **拦的是「全部写调用」而不是「某一次写调用」**：只验首次写入时，
    后续路径上漏带存活期的写不会被发现，而那种键会永久留存。

    **这条判据能失败**：任一写入点漏传存活期即转红。
    """
    cache = _RecordingCache()
    receiver = _receiver(cache)
    headers, body = _payload("n-1")
    await receiver.receive(headers, body)
    assert cache.writes, "未发生任何写入，判据未验到目标"
    for key, ttl in cache.writes:
        assert ttl is not None and ttl > 0, f"键 {key} 的写入未带存活期：{ttl}"
        assert ttl == DEFAULT_DEDUPE_TTL_S, f"存活期与默认值不符：{ttl}"


@pytest.mark.anyio
async def test_dedupe_uses_conditional_write_not_plain_set():
    """判重走条件写入，不走无条件写。

    **无条件写等于没有判重**：读—判—写三步之间存在窗口，并发重试会双双通过判重，
    同一通知被回灌两次。回灌有副作用、非天然幂等。

    **这条判据能失败**：改用无条件写即转红——那时无条件写调用数不为零。
    """
    cache = _RecordingCache()
    receiver = _receiver(cache)
    headers, body = _payload("n-2")
    await receiver.receive(headers, body)
    assert cache.plain_set_calls == 0, "判重不得使用无条件写"


@pytest.mark.anyio
async def test_same_id_same_body_is_idempotent_duplicate():
    """同标识同报文 → 判为重复，幂等吸收且不重复回灌。

    **返回成功而非错误**：重试同一通知本就该被吸收，对投递方而言这是成功。
    返回错误会让投递方继续重试，而每次都被判重复——重试永不收敛。
    """
    cache = _RecordingCache()
    orchestrator = _Orchestrator()
    receiver = _receiver(cache, orchestrator)
    headers, body = _payload("n-dup")
    first = await receiver.receive(dict(headers), body)
    second = await receiver.receive(dict(headers), dict(body))
    assert first["status"] == "accepted", first
    assert second["status"] == "duplicate", second
    assert orchestrator.accepted == 1, f"重复通知不应二次回灌：{orchestrator.accepted}"


@pytest.mark.anyio
async def test_same_id_different_body_is_conflict():
    """同标识**异报文** → 判为冲突，回 409。

    **这是三态里最容易漏掉的一态**：只比对标识时，这种情形会被静默按重复吸收，
    而那份不同的报文承载的是一份真实结果，就此丢失。同标识异报文说明对端复用了
    通知标识，或其实现有缺陷——两种都该让对端知道，不该由我方吞掉。

    **这条判据能失败**：判重记录改回写固定值即转红——那时无从比对报文是否相同。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import CallbackRejected

    cache = _RecordingCache()
    receiver = _receiver(cache)
    headers, body = _payload("n-conflict")
    await receiver.receive(dict(headers), body)

    other = {"taskId": "t-2", "status": {"state": "TASK_STATE_FAILED"}}
    with pytest.raises(CallbackRejected) as exc:
        await receiver.receive(dict(headers), other)
    assert exc.value.status == 409, f"同标识异报文应回 409，实得 {exc.value.status}"


@pytest.mark.anyio
async def test_digest_is_key_order_insensitive():
    """报文摘要与键序无关——键序不同的同一份报文仍判为重复，不是冲突。

    **不做排序会让正常重试报冲突**：序列化顺序不稳定时，同一份报文两次得到不同摘要，
    第二次即被判为同标识异报文。那是一次假冲突，且只在偶然的键序变化下出现，
    表现为间歇性失败。
    """
    cache = _RecordingCache()
    receiver = _receiver(cache)
    headers = {"X-A2A-Notification-Id": "n-order"}
    await receiver.receive(dict(headers), {"taskId": "t-1", "status": {"state": "S"}})
    # 同样的内容，键序颠倒
    result = await receiver.receive(
        dict(headers), {"status": {"state": "S"}, "taskId": "t-1"}
    )
    assert result["status"] == "duplicate", f"键序不同不应判为冲突：{result}"


@pytest.mark.anyio
async def test_concurrent_same_notification_accepted_once():
    """同一通知并发到达时，**有且仅有一次**被回灌。

    上一条验「用了条件写入」，这一条验「条件写入真的起作用」——
    二者缺一不可：一个调用了条件写入却忽略其返回值的实现会通过上一条。

    **这条判据能失败**：忽略条件写入的返回值、无论真假都继续回灌即转红。
    """
    cache = _RecordingCache()
    orchestrator = _Orchestrator()
    receiver = _receiver(cache, orchestrator)
    headers, body = _payload("n-3")
    await asyncio.gather(*(receiver.receive(dict(headers), body) for _ in range(5)))
    assert orchestrator.accepted == 1, (
        f"同一通知应只回灌一次，实得 {orchestrator.accepted} 次"
    )
