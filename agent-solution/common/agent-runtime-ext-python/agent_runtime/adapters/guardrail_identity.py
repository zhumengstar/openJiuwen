# coding: utf-8

"""护栏审计身份的构造与执行上下文绑定（Feat-DFX-003b，§4.8）。

护栏的五个归属字段（租户、调用链、任务、运行时、客户端引用）加会话标识在
**入口**（A2A 执行器、自定义 REST 路由；总线经标准入口执行器自动覆盖）构造
为 ``GuardrailIdentity`` 并绑定到执行上下文；护栏回调（消费侧）只读不生成。
本模块承载「构造 + 绑定 + 读取」三件事，不碰请求对象与协议库：

- ``build_guardrail_identity`` 是纯函数：按 §4.8.1 的降级规则把入口收到的
  字段汇总为 ``GuardrailIdentity``（冻结），被降级或留空的字段名记入
  ``degraded``；
- ``open_guardrail_identity_scope`` / ``current_guardrail_identity`` 用**按会话
  标识的进程内登记表**承载身份（照上游 Java `GuardrailAuditScope`）：框架把
  智能体循环放在入口之前建好的任务组里，入口绑的执行上下文变量传不到护栏回调，
  能跟到回调里的只有会话。消费侧按自己所在会话查表，查不到即降级（**不拒绝**，照上游 Java）。

## 为什么身份载体是另一个对象而不是复用日志辅助件

``adapters/log_call_identity.py`` 的 ``current_trace_identity`` 等约定「拿不
到留空、不猜、不兜底」，那是日志辅助件对自己返回值的约定。护栏的身份载体是
审计归属对象，缺失字段要按 §4.8.1 降级并标记（租户/客户端引用缺省生成、
``trace_id`` 留空），不能照搬「留空不兜底」。两者是不同对象，互不替代。沿革见台账 NAR-0005。
"""
from __future__ import annotations

import threading
import uuid
from dataclasses import dataclass
from typing import Optional

#: 总线桥接写入协议库调用上下文状态表的键，值为信封租户（§4.8.1）。
#:
#: 总线路径不改请求头映射、``ServeRequest.tenant_id`` 保持为空，审计身份在
#: 请求租户为空时取这个状态表键；HTTP 客户端写不进服务端构造的状态表。
INGRESS_TENANT_STATE_KEY = "ingress_tenant_id"

#: 进程启动时生成的实例标识，进程生命周期内不变；多副本互不相同。
#:
#: 取模块级常量的理由：审计的运行时标识必须在回调任务内补齐，而它不随请求
#: 变化——进程级常量即可，不引入「每次构造都生成」的漂移面（§4.8.1）。
RUNTIME_ID: str = uuid.uuid4().hex


@dataclass(frozen=True)
class GuardrailIdentity:
    """本次请求的审计归属（冻结，§4.8.1）。

    ``trace_id`` 与 ``degraded`` 之外的字段由入口保证非空；入口漏绑（某字段
    为空）时消费侧失败关闭（§4.8.1 消费侧判定，判在适配子类）。
    ``degraded`` 列出被降级生成默认值或留空的记录键名（蛇形），无则空元组。
    """

    tenant_id: str
    trace_id: str
    task_id: str
    runtime_id: str
    client_ref: str
    conversation_id: str
    degraded: tuple[str, ...] = ()


def _is_blank(value: object) -> bool:
    """``None``、空串或全空白视为「未给」。

    身份字段是传输头/元数据值，按常规空白判定（区别于用户反馈的 U+0020
    裁剪，那归受理件）。
    """
    if value is None:
        return True
    if isinstance(value, str):
        return value.strip() == ""
    return False


def build_guardrail_identity(
    *,
    tenant_id: str,
    ingress_tenant_id: str = "",
    trace_id: str = "",
    client_ref: str = "",
    task_id: str,
    conversation_id: str,
) -> GuardrailIdentity:
    """按 §4.8.1 的降级规则把入口字段汇总为身份载体（纯函数）。

    降级规则（被降级或留空的字段名记入 ``degraded``）：

    - ``tenant_id``：请求租户非空取请求租户；否则总线信封租户（
      ``ingress_tenant_id``）非空取信封租户；两者都缺降级为 ``"default"``
      并标记。协议库 ``params.tenant`` 不采信（客户端自填）。
    - ``trace_id``：缺失**不生成**，留空并标记（§4.8.1，按 Java 实现取「记
      空」一侧）。
    - ``client_ref``：缺失降级为 ``"unknown"`` 并标记。
    - ``task_id`` / ``runtime_id`` / ``conversation_id``：入口保证非空，不降级。
    """
    degraded: list[str] = []

    if _is_blank(tenant_id):
        if _is_blank(ingress_tenant_id):
            final_tenant = "default"
            degraded.append("tenant_id")
        else:
            final_tenant = str(ingress_tenant_id)
    else:
        final_tenant = str(tenant_id)

    if _is_blank(trace_id):
        final_trace = ""
        degraded.append("trace_id")
    else:
        final_trace = str(trace_id)

    if _is_blank(client_ref):
        final_client = "unknown"
        degraded.append("client_ref")
    else:
        final_client = str(client_ref)

    return GuardrailIdentity(
        tenant_id=final_tenant,
        trace_id=final_trace,
        task_id=task_id,
        runtime_id=RUNTIME_ID,
        client_ref=final_client,
        conversation_id=conversation_id,
        degraded=tuple(degraded),
    )


def ingress_tenant_of(call_context: object) -> str:
    """从协议库调用上下文的状态表取信封租户；取不到返回空串（§4.8.1）。

    ``call_context`` 是协议库的调用上下文对象，其状态表（``state``）由服务端
    构造、HTTP 客户端写不进；总线桥接把信封租户写进 ``INGRESS_TENANT_STATE_KEY``
    键。这里只做一次键读，读不到（键缺、状态表缺、值非字符串）都返回空串，
    让调用方决定降级。
    """
    state = getattr(call_context, "state", None)
    if not isinstance(state, dict):
        return ""
    value = state.get(INGRESS_TENANT_STATE_KEY)
    if isinstance(value, str):
        return value
    return ""


#: 按会话标识的身份登记表（`{会话标识: 本次请求的 GuardrailIdentity}`）。
#:
#: **为什么是会话而不是执行上下文变量**：框架把智能体循环放在入口之前就建好的
#: 任务组里（`openjiuwen/core/runner/runner.py` 的根任务组宿主协程由 `Runner.write`
#: 启动时创建），入口绑定的上下文变量传不到护栏回调（回调里读到的是 `None`），
#: 以它为依据加守卫会把真实工具调用全部误杀。
#: 能跟到回调里的只有会话：框架在它自己执行任务的上下文里置了当前会话，
#: 回调侧 `get_current_session().get_session_id()` 可读，且逐字等于入口的会话标识。
#: 照上游 Java `GuardrailAuditScope` 同形实现（同键同语义）。
#:
#: **并发前提**：登记表由普通 `dict` 承载，读写都在同一把进程内锁里（`_REGISTRY_LOCK`）。
#: 上游 Java 用 `ConcurrentHashMap`；本侧的登记/撤销是「读当前项 → 比较 → 写回」三步，
#: 无锁时跨线程不原子，故显式加锁。锁只包住字典操作，不跨越任何 `await`。
# 状态外置豁免：本表登记的是**在途请求的护栏审计身份**，请求进入时登记、请求结束即由入口撤销，
# 不跨请求、不跨副本——身份的真值来自本次请求自身（请求头与调用上下文），丢了随下一次请求重建，
# 不需要也不应该外置。与上游 Java `GuardrailAuditScope` 的进程内按会话映射同形。依据
# `L2-host-obligations.md` 的 `§3`（状态存储与回收）：该原则的射程是 Task 状态本身。
# 沿革见台账 NAR-0006。
_BY_CONVERSATION: dict[str, GuardrailIdentity] = {}
_REGISTRY_LOCK = threading.Lock()


def _session_id_of_current_task() -> str:
    """当前回调所在会话的标识；取不到返回空串（§4.8.1 消费侧读取）。"""
    try:
        from openjiuwen.core.session import get_current_session  # noqa: PLC0415

        session = get_current_session()
    except Exception:  # noqa: BLE001 - 取会话失败按「查不到」处置
        return ""
    if session is None:
        return ""
    getter = getattr(session, "get_session_id", None)
    if callable(getter):
        try:
            return str(getter() or "")
        except Exception:  # noqa: BLE001
            return ""
    return ""


class GuardrailAuditScope:
    """一次请求的身份登记句柄：受理处 `open`，结束时 `close` 恢复此前登记。

    对照上游 Java `GuardrailAuditScope`：会话标识空白时**不登记**（回调按会话查表，
    键为空就永远查不到，登记无意义）；`close()` **有条件下**撤销——只有当表里当前
    仍是本次登记的这份身份时才移除或恢复此前那份，避免把同会话后续请求的登记抹掉。

    **已知限制（照上游同形，不自创修复）**：同会话并发两个请求时，A 先登记、B 后登记；
    A 先 `close()` 时表里当前是 B，条件不成立因而什么都不做；B 后 `close()` 时表里当前是
    B 的那份，于是恢复到它登记前的那份——**留在表里的是先结束的 A**。此后该会话的护栏
    回调读到的是 A 的身份，而仍在跑的 B 已经不在表里。这是上游 `GuardrailAuditScope`
    的同一行为，登记为限制，本侧不另造修复。
    登记表只随 `close()` 收缩；未撤销的登记（泄漏）会在进程生命周期内累积。
    """

    __slots__ = ("_key", "_bound", "_previous")

    def __init__(
        self, key: str, bound: Optional[GuardrailIdentity], previous: Optional[GuardrailIdentity]
    ) -> None:
        self._key = key
        self._bound = bound
        self._previous = previous

    @classmethod
    def open(cls, identity: GuardrailIdentity) -> "GuardrailAuditScope":
        """按身份的会话标识**登记**并返回句柄；标识空白时不登记（返回空句柄）。

        登记在 `open` 里完成（与上游同名方法的语义一致），调用方不必再另调一步。
        """
        key = identity.conversation_id
        if _is_blank(key):
            return cls("", None, None)
        with _REGISTRY_LOCK:
            previous = _BY_CONVERSATION.get(key)
            _BY_CONVERSATION[key] = identity
        return cls(key, identity, previous)

    def __enter__(self) -> "GuardrailAuditScope":
        return self

    def close(self) -> None:
        """撤销本次登记；表里当前不是这一份（被同会话后来的请求覆盖）就什么都不做。"""
        if not self._key or self._bound is None:
            return
        with _REGISTRY_LOCK:
            if _BY_CONVERSATION.get(self._key) is not self._bound:
                return
            if self._previous is None:
                _BY_CONVERSATION.pop(self._key, None)
            else:
                _BY_CONVERSATION[self._key] = self._previous

    def __exit__(self, *exc_info: object) -> None:
        self.close()


def guardrail_identity_of(conversation_id: str) -> Optional[GuardrailIdentity]:
    """按会话标识查登记表；空白标识或查不到返回 ``None``（§4.8.1）。"""
    if _is_blank(conversation_id):
        return None
    with _REGISTRY_LOCK:
        return _BY_CONVERSATION.get(conversation_id)


def open_guardrail_identity_scope(identity: GuardrailIdentity) -> GuardrailAuditScope:
    """受理请求时登记并返回句柄（入口调用，§4.8.1）。"""
    return GuardrailAuditScope.open(identity)


def current_guardrail_identity() -> Optional[GuardrailIdentity]:
    """消费侧读取：按当前回调所在会话查登记表（§4.8.1）。

    查不到（未经入口登记的直接调用、或会话标识取不到）返回 ``None``；消费侧据此
    **降级不拒绝**：该条审计记录缺的字段取空串、`degraded` 列出缺的键名并记警告
    （照上游 Java `SessionGuardrailAuditIdentity` 与 `GuardrailAuditDispatcher.enrich`）。
    沿革见台账 NAR-0008。
    """
    return guardrail_identity_of(_session_id_of_current_task())


__all__ = [
    "GuardrailAuditScope",
    "GuardrailIdentity",
    "INGRESS_TENANT_STATE_KEY",
    "RUNTIME_ID",
    "build_guardrail_identity",
    "current_guardrail_identity",
    "guardrail_identity_of",
    "open_guardrail_identity_scope",
    "ingress_tenant_of",
]
