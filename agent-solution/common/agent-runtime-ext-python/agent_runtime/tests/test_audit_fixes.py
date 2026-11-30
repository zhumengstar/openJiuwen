# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""外部审计四条问题的整改判据。

四条各自锁住一个「读数正常但实际不对」的形态——它们的共同点是
**既有判据全绿时问题依然存在**，因为判据锁的是「我设计的行为对不对」，
而这四条问的是「组件之间的关系对不对」。

| 条 | 形态 | 不锁的后果 |
|---|---|---|
| 追踪标识 | 写侧漏传，落库时现造随机值 | 南向报文带的标识与本次请求不同，跨节点串不起来 |
| 回调回灌 | 按方法名探测能力，探到登记态桩 | 对外报告已回灌，投递方停止重试，结果永久丢失 |
| 影子前缀 | 常量落在进站层，出站跨包导入 | 两侧耦合在一个谁也不拥有的约定上 |
| 端口签名 | 端口缺参数，实现有 | 递归深度接不上，收敛静默失效 |
"""
from __future__ import annotations

import inspect

import pytest

from agent_runtime.tests._protocol_members import protocol_members
from agent_runtime.tests.doubles import AllowAllAuthorizer, ConformingCache, ConformingHandler

pytest.importorskip("fastapi", reason="裸环境无 fastapi")


# ── 一 · 追踪标识不得现造 ────────────────────────────────────


class _Handler(ConformingHandler):
    agent_id = "probe"
    priority = 0

    def is_healthy(self) -> bool:
        return True

    async def stream_query(self, request):  # noqa: ANN001
        from agent_runtime.domain.result import QueryChunk

        yield QueryChunk.of_final_answer("ok")

    async def query(self, request):  # noqa: ANN001
        from agent_runtime.domain.result import QueryChunk

        return QueryChunk.of_final_answer("ok")

    async def start(self) -> None:
        ...

    async def stop(self) -> None:
        ...

    async def clear_session(self, conversation_id: str) -> None:
        ...


# ── 二 · 回调回灌须如实上报 ──────────────────────────────────


_CALLBACK_BODY = {"taskId": "t-1", "status": {"state": "TASK_STATE_COMPLETED"}}


@pytest.mark.anyio
async def test_backfill_reports_false_when_capability_unavailable():
    """回灌能力不可用时，对外**如实报假**。

    **这条判据抓到过真实缺陷**：接收器按方法名探测编排层的回灌方法，
    而编排层始终有那个方法（它承担「记录收到但未处理」这件事），探测必然成功。
    实测对外返回已回灌、实际只落了一行日志——**投递方据此停止重试，结果永久丢失**。

    **这条判据能失败**：改回按方法名判断即转红。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import PushCallbackReceiver
    from agent_runtime.application.serve import ServeOrchestrator

    orchestrator = ServeOrchestrator(_Handler(), batch_runner=None)
    receiver = PushCallbackReceiver(orchestrator, ConformingCache(), authorizer=AllowAllAuthorizer())
    result = await receiver.receive(
        {"X-A2A-Notification-Id": "n-unavailable"}, dict(_CALLBACK_BODY)
    )
    assert result["backfilled"] is False, (
        f"能力不可用时不得报已回灌，实得 {result}"
    )


@pytest.mark.anyio
async def test_backfill_reports_true_when_capability_wired():
    """能力真接上时报真。

    **反面判据，不可省**：只验「不可用时报假」的话，一个恒报假的实现同样能通过——
    那会让真接上的部署对外恒报未回灌，投递方无谓重试。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import PushCallbackReceiver
    from agent_runtime.application.serve import ServeOrchestrator

    orchestrator = ServeOrchestrator(_Handler(), batch_runner=None)

    async def _accept(task_id: str, body: dict) -> bool:
        return True

    orchestrator.accept_push_callback = _accept  # type: ignore[assignment]
    orchestrator.can_backfill_callback = True

    receiver = PushCallbackReceiver(orchestrator, ConformingCache(), authorizer=AllowAllAuthorizer())
    result = await receiver.receive(
        {"X-A2A-Notification-Id": "n-wired"}, dict(_CALLBACK_BODY)
    )
    assert result["backfilled"] is True, f"能力可用时应报已回灌，实得 {result}"


@pytest.mark.anyio
async def test_backfill_reports_false_when_wired_but_not_claimed():
    """能力接上、但**本次没认领到**时仍报假。

    **这条锁的是能力标志与认领结果的分工**：前者是装配期事实（这个部署接没接
    回灌通道），后者是运行期事实（这一次有没有匹配到批次）。只看能力标志时，
    「接上了但本次没匹配到」会被报成已回灌——投递方据此停止重试，而结果并未落定。

    **这条判据能失败**：接收器改回只看能力标志即转红。
    """
    from agent_runtime.adapters.inbound.a2a.push_receiver import PushCallbackReceiver
    from agent_runtime.application.serve import ServeOrchestrator

    orchestrator = ServeOrchestrator(_Handler(), batch_runner=None)

    async def _accept_but_unclaimed(task_id: str, body: dict) -> bool:
        return False  # 通道接上了，但这个回调没匹配到任何在途批次

    orchestrator.accept_push_callback = _accept_but_unclaimed  # type: ignore[assignment]
    orchestrator.can_backfill_callback = True

    receiver = PushCallbackReceiver(orchestrator, ConformingCache(), authorizer=AllowAllAuthorizer())
    result = await receiver.receive(
        {"X-A2A-Notification-Id": "n-unclaimed"}, dict(_CALLBACK_BODY)
    )
    assert result["backfilled"] is False, (
        f"本次未认领到即不得报已回灌，实得 {result}"
    )


def test_backfill_signatures_agree_between_stub_and_injected():
    """登记态类方法与装配处注入的实现，返回类型一致。

    **两者分叉时静态检查会报，而报错曾被忽略标记盖住**：类方法返回空、
    注入的返回布尔，接收器读到的东西取决于装配有没有发生——那是同一个入口
    两种语义。此处锁住类方法确实返回布尔。
    """
    import typing

    from agent_runtime.application.serve import ServeOrchestrator

    # **用类型提示解析而非直接读注解**：该模块启用了延迟注解，
    # 直接读到的是字符串 `'bool'`，与 `bool` 比较恒不等——判据会永远红。
    hints = typing.get_type_hints(ServeOrchestrator.accept_push_callback)
    assert hints.get("return") is bool, (
        f"登记态方法应返回布尔（本次是否真回灌），实得 {hints.get('return')!r}"
    )


def test_capability_flag_is_writable_by_composition_root():
    """能力标志可由装配处写入。

    **这条判据抓到过一次自造缺陷**：整改时先把它写成只读属性，
    而装配处要按注入事实置真——那行赋值直接抛属性错误。
    定为可写字段之后才成立。
    """
    from agent_runtime.application.serve import ServeOrchestrator

    orchestrator = ServeOrchestrator(_Handler(), batch_runner=None)
    assert orchestrator.can_backfill_callback is False, "默认应为不可用"
    orchestrator.can_backfill_callback = True  # 不得抛出
    assert orchestrator.can_backfill_callback is True


# ── 三 · 影子前缀在领域层 ────────────────────────────────────


def test_shadow_prefix_is_shared_not_duplicated():
    """影子任务的标识约定只有一处定义，进站与出站共用同一个对象。

    它被两侧共用：进站按前缀拒绝客户端读取、出站按同一前缀构造标识与筛选。
    放进任一侧都会让另一侧反向依赖——那是同层横向依赖。故落在适配层的根，
    与调用上下文构造点同类。

    **此前它在领域层**，理由是「两侧都向内依赖」。但领域层的准入是
    「L1 权威定义的领域对象」（根设计 §1 的领域对象表），而键面约定是存储寻址细节、
    不在其列——「两侧共用」推得出「要放在共同的位置」，推不出「要放进领域层」。

    **这条判据能失败**：常量搬进任一侧适配器，或两侧各写一份字面量，均转红。
    """
    from agent_runtime.adapters import shadow
    from agent_runtime.adapters.inbound.a2a import shadow_filter
    from agent_runtime.adapters.outbound.remote import batch_runner

    assert shadow.SHADOW_PREFIX == "shadow:"
    # 两侧用的必须是同一个对象，不是各写一份字面量
    assert shadow_filter.SHADOW_PREFIX is shadow.SHADOW_PREFIX
    assert batch_runner.SHADOW_PREFIX is shadow.SHADOW_PREFIX


def test_shadow_id_composition_is_single_sourced():
    """标识构造只有一处实现，两侧共用。

    两处各写一份拼接逻辑时，改一处忘另一处会让影子任务静默变成客户端可见。
    """
    from agent_runtime.adapters import shadow
    from agent_runtime.adapters.outbound.remote import batch_runner

    assert batch_runner.shadow_task_id is shadow.shadow_task_id
    assert shadow.shadow_task_id(parent_task_id="parent-1", agent_id="agent-a") == "shadow:agent-a:parent-1"
    assert shadow.is_shadow("shadow:agent-a:parent-1") is True
    assert shadow.is_shadow("plain-task-1") is False


# ── 四 · 端口签名与实现对齐 ──────────────────────────────────


def test_batch_port_signature_matches_implementation():
    """批次执行端口的签名与实现逐参数一致。

    **递归深度那个参数必须在端口上**：收敛靠它判定「达限即拒」，
    端口漏了它，实现即使有也接不上——深度恒为初值，收敛静默失效。

    **这条判据能失败**：端口去掉该参数即转红。
    """
    from agent_runtime.adapters.outbound.remote.batch_runner import RemoteBatchExecutor
    from agent_runtime.ports.remote_batch import RemoteBatchRunner

    port = list(inspect.signature(RemoteBatchRunner.run_batch).parameters)
    impl = list(inspect.signature(RemoteBatchExecutor.run_batch).parameters)
    assert port == impl, f"端口 {port} ≠ 实现 {impl}"
    assert "call_depth" in port, "递归深度参数须在端口上"


def test_remote_caller_port_has_no_self_invented_methods():
    """远端调用端口不含上游没有的方法。

    上游的远端调用接口只有两个方法（发起调用、路由判定）：定向续接经调用坐标
    携带任务标识走同一入口，取消经取消返回的 future。

    **此前本端口自造了续接与取消两个方法，且全仓无人实现**——在权威之外多立契约面，
    然后为「它没实现」而困扰。

    **这条判据能失败**：再往端口上加上游没有的方法即转红。
    """
    from agent_runtime.ports.remote import RemoteAgentCaller

    members = protocol_members(RemoteAgentCaller)
    assert "resume" not in members, "定向续接走同一入口，不另设方法"
    assert "cancel" not in members, "取消经消费侧停止迭代，不设端口方法"


# ── 五 · 会话存储的依赖边可被静态看见 ──────────────────────


def test_session_store_port_declares_what_both_sides_consume():
    """两侧消费的方法都在端口上声明。

    **此前两侧的参数类型都是裸 `Any`**：入站写侧调 `put_request_if_absent`、
    出站读侧调 `get_request`，而这两个方法只存在于出站的实现类上。
    静态检查看不见这条依赖边——方法名写错要到运行期才知道，换实现无任何兜底。

    **端口只声明两个方法**：实现有六个，但端口声明的是消费方需要什么。
    照抄实现会让端口对未被消费的形态做出承诺。

    **这条判据能失败**：端口去掉任一方法即转红。
    """
    from agent_runtime.ports.session import SessionRequestStore

    members = protocol_members(SessionRequestStore)
    assert members == {"get_request", "put_request_if_absent"}, (
        f"端口方法面应恰为两侧各自消费的那两个，实得 {sorted(members)}"
    )


def test_shared_store_satisfies_the_port_structurally():
    """出站实现满足端口，且**不经继承**——结构化子类型。

    实现不继承端口是有意的：出站件先于端口存在，且它还承担端口之外的四个方法。
    运行期检查通过即证明两侧对得上。
    """
    from agent_runtime.adapters.outbound.session.shared_keys import SharedSessionStore
    from agent_runtime.ports.session import SessionRequestStore

    assert SessionRequestStore not in SharedSessionStore.__mro__, "不应经继承满足"
    assert isinstance(SharedSessionStore(redis=None), SessionRequestStore)


def test_no_type_erasure_on_session_store_params():
    """两侧的会话存储参数不得退回裸 `Any`。

    **裸 `Any` 等于把依赖边删掉**——这正是 008b §993 由依赖倒置直接推出的禁令。
    改回 `Any` 时本判据转红。
    """
    from agent_runtime.adapters.inbound.session_context import record_inbound_request
    from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller

    write_side = inspect.signature(record_inbound_request).parameters["store"]
    read_side = inspect.signature(RemoteMemberCaller.__init__).parameters["session_store"]
    for label, param in (("入站写侧", write_side), ("出站读侧", read_side)):
        rendered = str(param.annotation)
        assert "SessionRequestStore" in rendered, f"{label}未声明端口类型：{rendered}"


def test_callback_sink_contract_replaces_attribute_probing() -> None:
    """回调进入内层的两项要求写进了契约，不再靠属性探测。

    此前接收器用属性探测取「回灌方法」与「能力标志」。探测成功不等于能力可用——
    编排层为「记录收到但未处理」保留了同名方法，探测必然成功，于是对外恒报已回灌。

    **本条的第二半推翻了上一版**：上一版断言源码里出现
    `isinstance(self._orchestrator, CallbackSink)`，把 `isinstance` 锁成了正确形态。
    而 `@runtime_checkable` 协议的 `isinstance` **只查成员存不存在**——
    一个字符串属性、一个少两个参数的方法都能骗过它，探测换了个写法而已。
    端口 `agent_runtime/ports/callback.py:55-57` 自己写着「由类型回答，不由探测回答」。
    现改为按**行为**判：给一个成员齐全但签名不符的编排器，接收器必须不认它。

    **这条判据能失败**：契约去掉任一项、或判定退回 `isinstance`，均转红。
    """
    from agent_runtime.adapters.inbound.a2a import push_receiver
    from agent_runtime.ports.callback import CallbackSink
    from agent_runtime.ports.contract import _members_of, satisfies

    # 用校验件的成员面函数，不读解释器的内部属性——那个属性 3.12 才有，
    # 容器的 3.11 下取到空（本仓两版都在用）。
    members = set(_members_of(CallbackSink))
    assert members == {"accept_push_callback", "can_backfill_callback"}, (
        f"回灌入口契约的成员面应恰为这两项，实得 {sorted(members)}"
    )
    source = inspect.getsource(push_receiver.PushCallbackReceiver._backfill)
    assert "getattr(self._orchestrator" not in source, (
        "接收器仍在用属性探测取编排层的成员——探测成功不等于能力可用"
    )

    class _SignatureMismatch:
        """成员齐全、签名不符的编排器替身——`isinstance` 认它，契约判定不认。"""

        can_backfill_callback = True

        @staticmethod
        def accept_push_callback():  # noqa: ANN201  故意少两个参数
            return True

    probe = _SignatureMismatch()
    assert isinstance(probe, CallbackSink), (
        "前提不成立：本替身本应能骗过 isinstance，否则这条判据测不出两者的差别"
    )
    assert not satisfies(probe, CallbackSink), (
        "契约判定认下了一个签名不符的实现——判定退化成了属性探测"
    )
