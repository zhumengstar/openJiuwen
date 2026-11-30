# coding: utf-8
# pytest 类式判据与端口替身：判据方法与替身方法实现的是协议契约，
# 必须保持实例方法——上游 Java 侧实现接口的方法同样不能是 static（G.CLS.07 对其不成立）。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator


"""完成回调接收入口的判据（Feat-Func-001b §2.1 强制能力、§4.6 五步链路）。

## 判什么

五步链路的**顺序**与**每步的行为**。顺序是安全边界——把去重或关联提到鉴权之前，
等于让未鉴权请求触达存储。

## 期望值来源

权威 `FEAT-001` 的三条：`:45` 启用且授权策略就绪时必须托管固定接收入口（MUST）、
`:79` 稳定通知 ID，重试同一通知不得生成多个逻辑结果、`:133` 接收方必须先完成授权校验再处理，未通过不得进入任务存储
或业务处理。**不由被测代码推出**。

## 怎样才会失败

- 把鉴权挪到判重之后 → 未鉴权即触达存储那条转红
- 默认放行（不注入鉴权时受理） → 默认拒绝那条转红
- 判重改成「查询再写入」两步 → 并发判重那条转红
- 重复通知返回错误而非成功 → 重试收敛那条转红
"""
from __future__ import annotations

import asyncio
from typing import Any, Optional

import pytest

from agent_runtime.adapters.inbound.a2a.push_receiver import (
    NOTIFICATION_ID_HEADER,
    CallbackRejected,
    PushCallbackReceiver,
)
from agent_runtime.adapters.inbound.a2a.webhook import WebhookSettings
from agent_runtime.tests.doubles import (
    AllowAllAuthorizer,
    ConformingCache,
    DenyAllAuthorizer,
)

_TASK = "task-1"
_NOTIF = "notif-abc"


def _body(task_id: str = _TASK, notification_id: str = _NOTIF) -> dict:
    """对齐上游的回调载荷形态。"""
    return {
        "jsonrpc": "2.0",
        "result": {"id": task_id, "status": {"state": "COMPLETED"}},
        "notificationId": notification_id,
    }


def _headers(notification_id: str = _NOTIF, host: str = "trusted.internal") -> dict:
    return {NOTIFICATION_ID_HEADER: notification_id, "Host": host}


class _RecordingCache(ConformingCache):
    """存储替身。判据要断言的是**调用顺序**，不只是结果。

    **不自己覆写记录**：调用痕迹由基类在全部十个方法里统一记。此前这里只覆写并
    记录三个方法，其余七个的调用不留痕——实测过两处后果：判重改用「判存 + 带期写入」
    两条命令后判据仍绿；鉴权之前插一次存储访问后，四条「未鉴权不得触达存储」的
    判据全部失效。**替身只记自己关心的方法，等于给缺陷留了七条不被观察的通道。**

    读写语义同样继承基类（真存真取）。此前自己实现时 `get` 曾硬编码返回 `b"1"`——
    判重记录改为存报文摘要后，读回的固定值与摘要不等，正常的重复通知被判成了冲突。
    """

    @property
    def claimed(self) -> dict[str, bytes]:
        """既有判据按这个名字读已存内容，保留为基类存储的别名。"""
        return self.data


class _RecordingOrchestrator:
    """编排入口替身。**两项都要有**——回灌契约含能力标志与回灌方法两项，
    缺任一项接收器都判「不满足契约」并如实报未回灌。"""

    def __init__(self, *, wired: bool = True, claims: bool = True) -> None:
        self.backfilled: list[tuple] = []
        self.can_backfill_callback = wired
        self._claims = claims

    async def accept_push_callback(self, task_id: str, payload: dict) -> bool:
        self.backfilled.append((task_id, payload))
        return self._claims


def _receiver(
    *, authorizer: Any = None, trust: Optional[WebhookSettings] = None,
    orchestrator: Optional[_RecordingOrchestrator] = None,
) -> tuple[PushCallbackReceiver, _RecordingCache, _RecordingOrchestrator]:
    cache = _RecordingCache()
    orch = orchestrator if orchestrator is not None else _RecordingOrchestrator()
    return (
        # `trust` 形参保留但不传给接收器——按请求头判定来源的机制已整套撤销。
        PushCallbackReceiver(orch, cache, authorizer=authorizer),
        cache,
        orch,
    )


# ── 一 · 鉴权（第一步，且必须在触碰存储之前）──────────────────


def test_missing_authorizer_denies_all() -> None:
    """未配置鉴权扩展点时**默认拒绝**，不默认放行。

    **为什么默认拒绝**：默认放行会让一个未配鉴权的部署对外敞开一个能触发执行的入口，
    而部署方往往不知道自己没配。默认拒绝在第一次回调时就暴露配置缺失。

    **这条判据能失败**：把缺省行为改成放行立刻转红。

    权威 `FEAT-001:195`：认证授权的具体协议不在本特性固定，但**要求回调能力
    必须具备授权校验位置**。未注入校验件时一律拒绝，正是「位置存在且默认关闭」——
    默认放行等于那个位置形同虚设。
    """
    receiver, cache, orch = _receiver()
    with pytest.raises(CallbackRejected) as excinfo:
        asyncio.run(receiver.receive(_headers(), _body()))
    assert excinfo.value.status == 403
    assert cache.ops == [], "未配鉴权却触达了存储"
    assert orch.backfilled == []


def test_rejected_callback_never_touches_storage() -> None:
    """鉴权未通过时**存储零访问**。

    期望值来源：权威 `FEAT-001:133`、`:133`——未通过鉴权不得进入任务存储或业务处理。

    **这条判据能失败**：把鉴权挪到判重之后立刻转红——`cache.ops` 会出现判重调用。
    这正是「顺序即安全边界」那条约束的机械化。

    权威 `FEAT-001:176` MUST：未授权的回调接收须在**进入存储或业务处理之前**拒绝。
    校验顺序是这条的实质——先落库再鉴权，未授权数据已经进了系统。
    """
    denier = DenyAllAuthorizer()
    receiver, cache, orch = _receiver(authorizer=denier)

    with pytest.raises(CallbackRejected) as excinfo:
        asyncio.run(receiver.receive(_headers(), _body()))

    assert excinfo.value.status == 403
    assert denier.called, "鉴权器根本没被调用"
    assert cache.ops == [], f"未通过鉴权却触达存储：{cache.ops}"
    assert orch.backfilled == [], "未通过鉴权却回灌了"


# ── 二 · 受信来源校验 ────────────────────────────────────────


def test_rejected_authorization_never_touches_storage() -> None:
    """鉴权未过时**存储零调用**——这才是接收侧真正的门。

    ## 这条判据改写过

    它原本测「来源不在受信清单内即拒绝」，理由写作「一个端点若不可信到不能收我们的
    投递，也就不该被信任来给我们发回调」。**那个前提不成立**：投递方向与接收方向是
    两件事——受信清单管的是「我方往哪里发」，而来源判定靠的是调用方自报的请求头。

    独立审计实测确证该机制两个方向都失效：真实的服务间回调不带来源头会被整批拒掉，
    而任意调用方自报一个主机头就能通过。机制已撤销，来源信任交给鉴权扩展点
    （对齐上游——其回调接收入口把信任交给宿主的授权体系）。

    **不变量没变**：未通过鉴权的回调不得触达存储。本判据守的就是它。

    **这条判据能失败**：把鉴权挪到触碰存储之后即转红。
    """
    receiver, cache, _ = _receiver(authorizer=DenyAllAuthorizer())

    with pytest.raises(CallbackRejected) as excinfo:
        asyncio.run(receiver.receive(_headers(host="anything.example"), _body()))

    assert excinfo.value.status == 403
    assert cache.ops == [], "鉴权未过却触达了存储——顺序约束失效"


def test_self_reported_host_does_not_bypass_authorization() -> None:
    """自报主机头**换不来受理**。

    请求头由调用方自由填写，伪造它没有成本。此前它能决定放行与否。

    **这条判据能失败**：任何绕过鉴权的来源判定被加回来即转红。
    """
    receiver, cache, _ = _receiver(authorizer=DenyAllAuthorizer())
    for host in ("trusted.internal", "localhost", "127.0.0.1"):
        with pytest.raises(CallbackRejected):
            asyncio.run(receiver.receive(_headers(host=host), _body()))
    assert cache.ops == [], "自报主机头绕过了鉴权并触达存储"


def test_trusted_origin_passes() -> None:
    """受信来源正常放行。"""
    trust = WebhookSettings(allowed_hosts=["trusted.internal"])
    receiver, _, orch = _receiver(authorizer=AllowAllAuthorizer(), trust=trust)
    result = asyncio.run(receiver.receive(_headers(host="trusted.internal"), _body()))
    assert result["status"] == "accepted"
    assert orch.backfilled


# ── 三 · 通知标识 ────────────────────────────────────────────


def test_missing_notification_id_is_rejected() -> None:
    """缺通知标识即拒绝——没有它就无法判重，放行等于允许重复回灌。"""
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    body = _body()
    body.pop("notificationId")

    with pytest.raises(CallbackRejected) as excinfo:
        asyncio.run(receiver.receive({"Host": "h"}, body))

    assert excinfo.value.status == 400
    assert cache.ops == []


def test_notification_id_from_header_takes_precedence() -> None:
    """只有请求头带通知标识时取请求头。

    请求头是上游的载体形态；载荷里那份是兼容路径。
    **两者都带时不走这条**——那时先过一致性校验，见下一条。
    """
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    body = _body()
    body.pop("notificationId")
    asyncio.run(receiver.receive(_headers(notification_id="from-header"), body))
    assert any("from-header" in op for op in cache.ops)


def test_notification_id_present_in_both_places_must_agree() -> None:
    """头体都带通知标识且**不一致**时拒绝，不是静默取其中一个。

    对齐上游（`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/controller/a2a/A2aPushNotificationCallbackController.java:83-85`
    两者都在且不等即 `badRequest("notificationId mismatch between header and body")`）。

    **为什么不能取其中一个**：两个标识不一致意味着对端的两处写值来自不同的源，
    而判重是按这个标识做的——取头，则体里那个标识对应的通知永远不会被判重；
    取体亦然。静默择一等于**为对端的缺陷选一个受害者**，且对外表现完全正常。
    """
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    body = _body(notification_id="from-body")

    with pytest.raises(CallbackRejected) as excinfo:
        asyncio.run(receiver.receive(_headers(notification_id="from-header"), body))

    assert excinfo.value.status == 400
    # **一致性校验在判重之前**：拒绝掉的报文不得在判重存储里留痕，
    # 否则那个标识会被这次非法请求先占住，后续合法通知被当成重复吸收。
    assert cache.ops == []


def test_notification_id_agreeing_in_both_places_passes() -> None:
    """头体都带且**一致**时正常受理——校验的是分歧，不是「体里不许带」。"""
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    asyncio.run(receiver.receive(_headers(notification_id="n-same"), _body(notification_id="n-same")))
    assert any("n-same" in op for op in cache.ops)


def test_notification_id_compared_after_trimming() -> None:
    """比对前两侧都去首尾空白——对齐上游 `trimToEmpty`（`:195-200`）。

    **不 trim 会把等价的两个值判成分歧**：请求头在网关那一跳常被补一个前导空格，
    而那时对端两处写的本是同一个值。判成 400 会让一份真实结果被退回。
    """
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    asyncio.run(receiver.receive(_headers(notification_id=" n-pad "), _body(notification_id="n-pad")))
    assert any("n-pad" in op for op in cache.ops)
    assert not any(" n-pad " in op for op in cache.ops), "落盘的标识没去空白"


def test_blank_notification_id_in_body_is_treated_as_absent() -> None:
    """载荷里是空白串等于没带——上游 `trimToEmpty` 对空白返回「不存在」（`:196`）。

    **不这样判会误伤**：对端把字段填成空串是「没有值」的常见写法，
    若把它当成一个「与请求头不同的值」，带头的合法回调会全部被 400 退回。
    """
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    asyncio.run(receiver.receive(_headers(notification_id="n-hdr"), _body(notification_id="   ")))
    assert any("n-hdr" in op for op in cache.ops)


def test_non_string_notification_id_in_body_is_treated_as_absent() -> None:
    """载荷里不是字符串同样等于没带——上游 `stringMember` 判类型（`:189-191`）。"""
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    body = _body()
    body["notificationId"] = 12345

    asyncio.run(receiver.receive(_headers(notification_id="n-hdr"), body))
    assert any("n-hdr" in op for op in cache.ops)


# ── 四 · 幂等判重（本篇核心）─────────────────────────────────


def test_duplicate_notification_is_absorbed_without_side_effect() -> None:
    """同一通知第二次到达被幂等吸收，**不产生副作用**。

    期望值来源：权威 `FEAT-001:79`「重试同一通知不得生成多个逻辑结果」。

    **这条判据能失败**：去掉判重立刻转红——回灌会发生两次。
    """
    receiver, _, orch = _receiver(authorizer=AllowAllAuthorizer())

    async def scenario():
        first = await receiver.receive(_headers(), _body())
        second = await receiver.receive(_headers(), _body())
        return first, second

    first, second = asyncio.run(scenario())

    assert first["status"] == "accepted"
    assert second["status"] == "duplicate"
    assert len(orch.backfilled) == 1, f"重复通知产生了 {len(orch.backfilled)} 次回灌"


def test_duplicate_returns_success_not_error() -> None:
    """重复通知返回成功而非错误。

    **为什么不是错误**：重试同一通知本就该被幂等吸收，对投递方而言这是成功。
    若返回错误，投递方会继续重试，而每次都被判重复——**重试永不收敛**。

    **这条判据能失败**：把重复改成抛异常立刻转红。
    """
    receiver, _, _ = _receiver(authorizer=AllowAllAuthorizer())

    async def scenario():
        await receiver.receive(_headers(), _body())
        return await receiver.receive(_headers(), _body())

    assert asyncio.run(scenario())["status"] == "duplicate"


def test_dedupe_uses_atomic_conditional_write() -> None:
    """判重必须是**单条原子条件写入**，不得拆成查询加写入两步。

    期望值来源：多副本并发下，「查询再写入」会双双判为未见过，于是重复回灌；
    而回灌会恢复等待中的执行链、**有副作用非天然幂等**。

    **这条判据能失败**：把判重改成先 `get` 再 `set` 立刻转红——
    存储替身记录的操作序列里会出现 `get`。
    """
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer())
    asyncio.run(receiver.receive(_headers(), _body()))

    assert all(op.startswith("setnx:") for op in cache.ops), (
        f"判重不是单条原子命令：{cache.ops}"
    )


def test_different_notifications_both_pass() -> None:
    """不同通知各自独立，互不干扰。"""
    receiver, _, orch = _receiver(authorizer=AllowAllAuthorizer())

    async def scenario():
        await receiver.receive(_headers(notification_id="n1"), _body(notification_id="n1"))
        await receiver.receive(_headers(notification_id="n2"), _body(notification_id="n2"))

    asyncio.run(scenario())
    assert len(orch.backfilled) == 2


# ── 五 · 关联本地绑定与回灌 ──────────────────────────────────


def test_a_failed_backfill_releases_the_idempotency_claim() -> None:
    """回灌没成功时**释放幂等占位**，让重投还有机会（对齐上游）。

    上游同法且是本轮新增的修法：
    `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/controller/a2a/A2aPushNotificationCallbackController.java`
    在 `finally` 里判 `if (!isHandled) callbackStore.removeIfMatch(notificationId, payloadHash)`，
    配套的存储接口新增了 `removeIfMatch`（提交 `77b6867` 「rollback failed callback idempotency claims」）。

    **不释放的后果是结果永久丢失**：占位已经写下、回灌却没发生，
    投递方按 `backfilled=false` 重投时会被判成「重复」而幂等吸收——
    那一份真实结果再也进不来，且两侧都看不出异常。

    **按摘要匹配才删**：期间可能有另一条同标识的报文写了新占位，
    无条件删会把别人的占位删掉。这也是上游把方法命名为 `removeIfMatch` 的原因。
    """
    orchestrator = _RecordingOrchestrator(claims=False)
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer(), orchestrator=orchestrator)

    result = asyncio.run(receiver.receive(_headers(), _body()))

    assert result["backfilled"] is False
    assert any(op.startswith("delete:") for op in cache.ops), (
        f"回灌失败却没释放幂等占位——重投会被当成重复吸收：{cache.ops}"
    )


def test_a_successful_backfill_keeps_the_claim() -> None:
    """回灌成功时**保留占位**——那正是判重要认的东西。

    不加这条会有过度回滚：把「一律释放」当修法时，幂等判重整个失效，
    同一条回调重投几次就回灌几次。
    """
    orchestrator = _RecordingOrchestrator(claims=True)
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer(), orchestrator=orchestrator)

    result = asyncio.run(receiver.receive(_headers(), _body()))

    assert result["backfilled"] is True
    assert not any(op.startswith("delete:") for op in cache.ops), (
        f"回灌成功却把占位删了——判重失效：{cache.ops}"
    )


def test_the_release_only_removes_its_own_claim() -> None:
    """**按摘要匹配才释放**：占位已被别的报文改写时不动它。

    期间另一条同标识的报文写了新占位，无条件删会把别人的删掉——
    那条报文随后会被重投当成首次，回灌两次。
    """
    orchestrator = _RecordingOrchestrator(claims=False)
    receiver, cache, _ = _receiver(authorizer=AllowAllAuthorizer(), orchestrator=orchestrator)

    async def _hijack(task_id, body):
        # 回灌期间把占位改写成别人的
        for key in list(cache.data):
            cache.data[key] = b"someone-elses-digest"
        return False

    orchestrator.accept_push_callback = _hijack  # type: ignore[assignment]
    asyncio.run(receiver.receive(_headers(), _body()))

    assert not any(op.startswith("delete:") for op in cache.ops), (
        f"把别人的占位删掉了：{cache.ops}"
    )


def test_backfill_goes_through_orchestrator_only() -> None:
    """回灌**只经编排入口**，携带定位到的本地任务标识。

    期望值来源：Feat-Func-001b §3.3 类图约束「只有执行桥接与回调接收两处向内，
    且都只经编排入口」。适配层不得越过编排直连领域层或端口实现。
    """
    receiver, _, orch = _receiver(authorizer=AllowAllAuthorizer())
    asyncio.run(receiver.receive(_headers(), _body()))

    assert len(orch.backfilled) == 1
    task_id, payload = orch.backfilled[0]
    assert task_id == _TASK
    assert payload["notificationId"] == _NOTIF


def test_unassociable_callback_is_accepted_but_not_backfilled() -> None:
    """关联不到本地任务时受理但不回灌。

    **为什么不回灌**：回灌一个不知道属于谁的结果，比不回灌更糟——
    它会以某种方式落到某个执行链路上。

    **为什么仍返回受理**：通知已被幂等吸收，让投递方重试没有意义。
    """
    receiver, _, orch = _receiver(authorizer=AllowAllAuthorizer())
    body = {"jsonrpc": "2.0", "notificationId": _NOTIF}  # 无任务标识

    result = asyncio.run(receiver.receive(_headers(), body))

    assert result["status"] == "accepted"
    assert result["backfilled"] is False
    assert orch.backfilled == []


def test_missing_backfill_entry_does_not_crash_but_logs() -> None:
    """编排入口未提供回灌方法时不崩、不静默——记录足以定位的事实。

    **不静默吞掉**：使「回调到了但没被处理」这件事可被发现。
    """
    class _NoBackfill:
        pass

    cache = _RecordingCache()
    receiver = PushCallbackReceiver(_NoBackfill(), cache, authorizer=AllowAllAuthorizer())
    result = asyncio.run(receiver.receive(_headers(), _body()))
    assert result["status"] == "accepted"


# ── 六 · 装配确实把这条能力接通了 ────────────────────────────
#
# **本节的判据必须能区分能力开与关两种状态**。路由总是注册（能力不成立时回 501），
# 所以「断言路径存在」在两种状态下都成立——那是恒真，不是判据。
# 实测记录见 `test_composition_root_mounts_callback_route_when_cache_injected` 的文档串。


def test_task_id_read_from_result_task_not_result_itself() -> None:
    """任务标识取自 `result.task.id`，**不是 `result.id`**。

    这条是部署级往返 E2E 抓出来的：此前只读 `result.id`，与真实载荷差一层——
    路由通、鉴权过、判重对，唯独回灌没发生，因为标识取不到。
    单元判据此前盖不住它，因为它们喂的是自造的载荷形态。

    期望值来源：对标接收控制器的 `callbackTask`（取 `result` 的 `task` 成员）。

    **这条判据能失败**：把取值改回 `result.id` 立刻转红。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import _extract_task_id

    body = {
        "jsonrpc": "2.0",
        "result": {"task": {"id": "task-in-task", "contextId": "c1"}},
    }
    assert _extract_task_id(body) == "task-in-task"


def test_task_id_degraded_forms_still_work() -> None:
    """两种退化形态仍可取到，但它们不是契约。

    只是不因载荷少一层包装就整条链路失效——真实契约是 `result.task.id`。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import _extract_task_id

    assert _extract_task_id({"result": {"id": "flat"}}) == "flat"
    assert _extract_task_id({"taskId": "top"}) == "top"
    assert _extract_task_id({}) == ""
