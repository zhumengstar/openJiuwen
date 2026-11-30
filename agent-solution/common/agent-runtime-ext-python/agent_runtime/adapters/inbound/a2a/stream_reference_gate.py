# coding: utf-8

"""标准订阅路径上的流引用闸门（`CL-58541c184acb`）。

## 这一件解决什么

权威 `CL-58541c184acb` 逐字写「`streamRef` 必须与 `taskId` 一起使用；`streamRef` 不替代
`taskId`」。签发与解析都做了还不够——**没有任何一处强制调用方在订阅时把引用带上**，
引用就退化成纯装饰：投影里带着它，而任何人拿着 `taskId` 都能订上那条流，
`CL-9715232f71f9`「内部可解析引用」随之落空。本件就是标准入口订阅路径上的那道切面；
签发端、解析端、投影形态各自的判据只验各自那一段，覆盖不到这里。

## 落点：包装标准处理器，不改协议库

上游用 AOP 切面拦 `onSubscribeToTask`
（`openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-bus-consumer/`
`src/main/java/com/openjiuwen/service/bus/consumer/stream/StreamReferenceSubscriptionAspect.java`）。
Python 侧没有 AOP，用与同仓既有两件（等待窗口包装、推送配置收敛）相同的包装形态：
按结构满足处理器契约、只覆写订阅这一个方法、其余属性转发直达。

## 适用边界：只管经总线创建的 Task

非经总线创建的 Task（客户端直连标准入口建的）从来没有流引用可带，
对它们要求引用等于把标准订阅整个关掉——而那是本 runtime 的主路径。
故先查准入记录：查得到才要求引用，查不到一律放行。上游同法。沿革见台账 NAR-0070。
"""
from __future__ import annotations

import logging
from typing import Any, AsyncGenerator

from agent_runtime.ports.bus import AdmissionStore, StreamReferenceResolving

_logger = logging.getLogger(__name__)

#: 承载流引用的请求头。与上游同位（其常量为 `X-OpenJiuwen-Stream-Ref`），
#: 本 runtime 的对外面统一用 `X-A2A-` 前缀，与同仓既有的通知标识头一致。
STREAM_REFERENCE_HEADER = "X-A2A-Stream-Ref"


class StreamReferenceRequired(RuntimeError):
    """订阅被闸门拒绝。

    **消息里用 `TASK_NOT_FOUND` 而不是「引用无效」**：与上游同语义
    （其 `validate` 三处拒绝分支抛的都是 `TaskNotFoundError`）。
    告诉调用方「引用不对」等于确认了那个 Task 存在——而调用方此刻
    恰恰没有证明自己有权知道这件事。
    """


class StreamReferenceGate:
    """在标准订阅建立之前校验流引用。

    参数 inner：被包装的请求处理器。未覆写的属性经转发直达它。
    参数 references：流引用解析端口。**只认解析这一个动作**——
        签发方在总线的进站适配件里，本件在标准入口这一侧，
        直接互相导入会让两个适配件耦合在一个谁也不拥有的约定上。
    参数 admissions：准入存储，用于回答「这个 Task 是不是经总线建的」。
    参数 runtime_tenant_id：本 runtime 在总线上的租户，请求未带租户时的回落值。
    """

    def __init__(
        self,
        inner: Any,
        *,
        references: StreamReferenceResolving,
        admissions: AdmissionStore,
        runtime_tenant_id: str,
    ) -> None:
        self._inner = inner
        self._references = references
        self._admissions = admissions
        self._runtime_tenant_id = runtime_tenant_id

    async def on_subscribe_to_task(
        self, params: Any, context: Any = None
    ) -> AsyncGenerator[Any, None]:
        """订阅一个 Task 的事件流；经总线创建的 Task 必须带有效引用。

        **校验发生在放行之前**：先让它订上再拒，流已经开了，
        调用方那一侧看到的是「订阅成功随后断开」，而那与拒绝是两回事。
        """
        task_id = str(getattr(params, "id", "") or "")
        if not await self._is_bus_task(task_id):
            # 非总线 Task：本闸门不适用，原样放行。
            async for event in self._inner.on_subscribe_to_task(params, context):
                yield event
            return

        reference = _header(context, STREAM_REFERENCE_HEADER)
        if not reference:
            # **拿不到请求头也算不合格**，不是「取不到就放行」——
            # 后者会让任何一条绕过 HTTP 层的调用路径成为闸门的旁路。
            _logger.warning(
                "经总线创建的 Task 被无引用订阅，已拒绝：task=%s", task_id
            )
            raise StreamReferenceRequired(
                f"TASK_NOT_FOUND: {task_id}"
            )

        tenant_id = str(getattr(params, "tenant", "") or "") or self._runtime_tenant_id
        if not self._references.resolve(reference, tenant_id=tenant_id, task_id=task_id):
            # **不区分「引用不存在」「绑到别的 Task」「过期」**：分开告知
            # 等于把引用表的内容一点点漏出去。日志里也只记结论。
            _logger.warning(
                "流引用校验未通过，已拒绝订阅：task=%s 租户=%s", task_id, tenant_id
            )
            raise StreamReferenceRequired(f"TASK_NOT_FOUND: {task_id}")

        async for event in self._inner.on_subscribe_to_task(params, context):
            yield event

    async def _is_bus_task(self, task_id: str) -> bool:
        """这个 Task 是不是经总线创建的。

        **读不通时返回否**（即放行）：准入存储故障是运行期常态，
        把它翻成「订阅一律失败」会让一个旁路组件的故障变成主路径的故障。
        代价是那段时间闸门不生效，故**必须留下可观察事实**——
        不记则对外表现是「一切正常」，而实际上引用校验整个停了。
        """
        if not task_id:
            return False
        try:
            record = await self._admissions.find_by_task_id(
                self._runtime_tenant_id, task_id
            )
        except Exception:  # noqa: BLE001  见方法文档：故障时放行且记事实
            _logger.warning(
                "准入记录读取失败，本次订阅跳过流引用校验：task=%s", task_id,
                exc_info=True,
            )
            return False
        return record is not None

    def __getattr__(self, name: str) -> Any:
        """其余属性原样转发——包装件只覆写订阅这一个方法。

        **不逐个列举方法名**：协议库的处理器方法面随版本演进，
        漏一个就让那条路径在包装之后消失，而调用方要到运行期才发现。
        """
        return getattr(self._inner, name)


def _header(context: Any, name: str) -> str:
    """从调用上下文取请求头，**大小写不敏感**。

    HTTP 头名不区分大小写而字典键区分：客户端按规范用小写发过来，
    精确匹配下取不到，于是每一次合法订阅都被拒——
    对外表现是「带了引用也订不上」。

    协议库把全部请求头放进 `context.state["headers"]`
    （`a2a-sdk 1.0.0 · server/routes/common.py` 的 `build_context`）。
    """
    state = getattr(context, "state", None)
    if not isinstance(state, dict):
        return ""
    headers = state.get("headers")
    if not isinstance(headers, dict):
        return ""
    lowered = name.lower()
    for key, value in headers.items():
        if str(key).lower() == lowered:
            return str(value or "").strip()
    return ""
