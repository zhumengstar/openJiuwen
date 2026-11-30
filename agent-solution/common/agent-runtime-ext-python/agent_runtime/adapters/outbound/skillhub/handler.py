# coding: utf-8

"""装饰处理器 SkillHubProxyHandler（Feat-Func-005b §3.2、§4.1、§4.2）。

## 装饰而非继承

上游用继承（其扩展处理器继承运行时处理器），本实现用组合。理由是 **Python 侧内层
实现有多个**（本地框架、远端代理、多功能适配），继承要为每个实现各写一个子类，
而它们之间没有任何共同的东西需要被特化——要加的只是「启动时取材、执行前移交」这
两句，与内层是哪一种实现无关。

## 未配置本特性时，这一层根本不存在

`wrap_with_skill_hub` 在没有协调器时**原样返回内层处理器**。回落到「套一层什么都
不做的装饰」不等价：那仍多一层对象、多一次方法调用，而且日后有人往里加一行就会
对所有部署生效。上位承诺的是「未配置时行为与没有本特性时逐字相同」。

## 它只做两件事，此外一律透传

启动时驱动一次取材、每次执行前做一次幂等的移交检查。**不改内层处理器产出的任何
一帧**，不改其失败语义，不碰会话清理。

## 装配入口的注入口也要透传

装配入口按名字探测处理器上的三个注入口：远端代理工具的安装件（`set_remote_tools`，
`bootstrap/remote_wiring.py` 的 `_inject_remote_tools`）、轨迹装配件（`set_trajectory`，
两个应用工厂）与响应元数据提供者（`set_response_metadata_provider`，响应元数据特性的装配根）。
装配根拿到的是本层，**本层不透传，探测就落空**：远端代理工具一个都装不上、轨迹不生效，
只留一条告警——开了 Skill Hub 的部署上远端委派整条失效。上游没有这层装饰：
`JiuwenCoreAgentExtHandler` 自己同时持有 SkillHub 与远端工具安装件，
`AgentCoreExtAutoConfiguration` 直接对它调 `setRemoteA2aToolInstaller`。

**按名单透传，内层有才有**：本层对这三个名字的回答与内层完全相同——内层没有这个注入口时
本层也没有，装配入口照常落到「没有注入口」那条告警上，而不是被本层吞掉。沿革见台账 NAR-0422。
"""
from __future__ import annotations

import logging
from typing import Any, AsyncIterator, Optional

from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.domain.aggregate import handle_stream_close_failure
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.handler import AgentHandler
from agent_runtime.ports.skill_hub import SkillTargetResolver

_logger = logging.getLogger(__name__)

#: 装配入口按名字探测、本层原样转给内层的注入口。见模块文档「装配入口的注入口也要透传」。
#: `bind_hosted_runner` 是托管运行器绑定点（Feat-Func-037b §4.6.4）：被技能中心代理包了一
#: 层的处理器不是 `AgentCoreHandler` 的子类，装配按能力探测该绑定点——不透传则开了技能
#: 中心的部署静默装不上托管运行器。
_FORWARDED_INJECTION_POINTS = frozenset(
    {
        "set_remote_tools",
        "set_trajectory",
        "set_guardrail",
        "set_response_metadata_provider",
        "set_request_context",
        "bind_hosted_runner",
    }
)


class SkillHubProxyHandler(AgentHandler):
    """在任意 `AgentHandler` 外面加一层「启动取材、执行前移交」。

    显式继承端口协议以获类型检查的结构符合性（与本仓其余处理器实现同法）。
    """

    def __init__(self, *, inner: AgentHandler, coordinator: SkillHubCoordinator) -> None:
        self._inner = inner
        self._coordinator = coordinator
        #: 托管模式（收到托管运行器绑定即为真）：协调器作为共享生命周期件由托管入口一次启停，
        #: 本代理的启停跳过它（Feat-Func-037b §4.6.4 表「技能中心协调器」行）。
        self._hosted = False

    def __getattr__(self, name: str) -> Any:
        """名单里的注入口取内层的同名方法；内层没有、或不在名单里，照常报属性不存在。

        只在常规查找落空时才进这里，本层自己定义的成员不受影响。
        """
        if name == "bind_hosted_runner":
            # 托管绑定点**只在内层有时才有**（装配按能力探测，T80）；透传之外记下托管模式，
            # 启停从此跳过协调器（它由托管入口作为共享生命周期件一次启停，§4.6.4）。
            inner_bind = getattr(self._inner, name)

            def _bind(runner: Any) -> None:
                inner_bind(runner)
                self._hosted = True

            return _bind
        if name in _FORWARDED_INJECTION_POINTS or name == "validate_hosted_runner":
            return getattr(self._inner, name)
        raise AttributeError(f"{type(self).__name__!r} object has no attribute {name!r}")

    # —— 装配面：镜像内层，使装配根对装没装这一层无感 ——

    @property
    def agent_id(self) -> str:  # type: ignore[override]
        return self._inner.agent_id

    @property
    def priority(self) -> int:  # type: ignore[override]
        return self._inner.priority

    def is_healthy(self) -> bool:
        """健康度由内层判定。**本层不参与就绪判定**——取材失败该不该阻断就绪，
        已经在启动路径上分层处置过了（致命分类抛出、取材类降级）。
        在这里再判一次会把降级态误报成不健康，而降级态下服务是可用的。
        """
        return self._inner.is_healthy()

    # —— 生命周期 ——

    def hand_over_coordinator(self) -> SkillHubCoordinator:
        """托管入口接管协调器的启停：返回协调器，本代理此后启停跳过它（Feat-Func-037b §4.6.4）。

        托管模式不能只靠托管运行器绑定来认：内层不是核心处理器时没有绑定点，托管入口仍把
        协调器并为共享生命周期件一次启停，代理若不知情就会再各启停一次（C18 邻近形态）。
        """
        self._hosted = True
        return self._coordinator

    async def start(self) -> None:
        """先取材、后启内层。**顺序不可换**。

        内层一旦可服务，请求就可能到达；那时材料还没就位，首个请求会白跑一次移交，
        而它本可以拿到材料。取材的失败分层在协调器内完成：致命分类从这里抛出去，
        内层不会被启动，就绪探测始终不通过。
        """
        if not self._hosted:
            await self._coordinator.start()
        await self._inner.start()

    async def stop(self) -> None:
        """与启动相反：先停内层（排水），再释放取材侧的连接资源。

        反过来的话，内层还在处理在途请求时移交所依赖的材料池已被拆掉。
        **内层关停失败不阻断取材侧的释放**——那会让连接资源随进程泄漏。
        """
        try:
            await self._inner.stop()
        finally:
            if not self._hosted:
                await self._coordinator.stop()

    async def clear_session(self, conversation_id: str) -> None:
        """原样透传。会话清理与 skill 材料无关——材料是实例级的，不随会话来去。"""
        await self._inner.clear_session(conversation_id)

    # —— 执行面 ——

    async def query(self, request: ServeRequest) -> QueryResponse:
        await self._hand_over()
        return await self._inner.query(request)

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        """移交后原样转发内层的帧流，**一帧不改、一帧不加**。"""
        await self._hand_over()
        _inner_stream = self._inner.stream_query(request)
        main_exc: BaseException | None = None
        try:
            async for chunk in _inner_stream:
                yield chunk
        except BaseException as exc:
            main_exc = exc
            raise
        finally:
            aclose = getattr(_inner_stream, "aclose", None)
            if callable(aclose):
                try:
                    await aclose()
                except Exception as close_exc:  # noqa: BLE001
                    if main_exc is None:
                        # 成功路径：只记警告，不改变请求结果（§2.3.1 / §1.2，主控 ee756ba1）。
                        # 抛出会把已成功返回给客户端的请求翻成失败，与存量行为不符。
                        _logger.warning(
                            "响应元数据：源流关闭异常（流已正常走完，仅记录，不改变请求结果）",
                            exc_info=close_exc,
                        )
                    elif isinstance(main_exc, GeneratorExit):
                        # 提前关闭：内层关闭失败只记警告、GeneratorExit 照原样传播（关闭中不另产帧）。
                        # 转了会让编排层在关闭中再产错误帧，落「async generator ignored GeneratorExit」。
                        _logger.warning(
                            "响应元数据：源流关闭异常（提前关闭，仅记录）",
                            exc_info=close_exc,
                        )
                    else:
                        # 错误路径照旧。
                        handle_stream_close_failure(close_exc, main_exc)

    async def _hand_over(self) -> None:
        """执行前的一次幂等移交检查。

        **移交发生在请求线上，不在后台任务里**：框架侧的技能注册表非并发安全，
        上游对同一约束有逐条记载，本实现照此设计。

        移交失败会抛出，本次请求随之失败——这是上位「启动阶段 required 移交失败时
        快速失败」在请求期移交形态下的落地。同一实例的后续请求不再重抛（协调器记账）。
        """
        await self._coordinator.hand_over(await self._resolve_target())

    async def _resolve_target(self) -> Optional[object]:
        """问内层要一个可接收 skill 的实例；要不到就返回空。

        **用协议判定而非属性探测**：`isinstance` 对运行期可检查协议只查成员存在，
        这里要的正是「有没有这个能力」，与属性探测同强度但把判据写在了协议名上——
        读代码的人能顺着协议找到它的契约，而 `getattr(inner, "resolve_skill_target")`
        指向不了任何东西。

        **解析异常在此吞掉**：拿不到实例不是错误，是这个部署形态下没有移交对象；
        让它抛出会把一个「本次请求没有 skill」变成「本次请求失败」。
        """
        if not isinstance(self._inner, SkillTargetResolver):
            return None
        try:
            return await self._inner.resolve_skill_target()
        except Exception:  # noqa: BLE001  见文档字符串
            _logger.warning("Skill Hub 目标实例解析失败，本次请求不做移交", exc_info=True)
            return None


def wrap_with_skill_hub(
    inner: AgentHandler, coordinator: Optional[SkillHubCoordinator]
) -> AgentHandler:
    """按有没有协调器决定套不套装饰层。

    参数 coordinator：为空表示本特性未启用或未装配——**原样返回内层处理器**，
        对象图与没有本特性时逐字相同。

    做成函数而不是让装配根自己写 `if`：装配点不止一处时，「未启用就别套」这条
    会被各写一遍，而漏写的那处不会有任何提示——它照样能跑，只是多了一层。
    """
    if coordinator is None:
        return inner
    # **内层配了任务对象工厂时不允许被包装**（详设 §4.1.1 末段、判据 F21）。
    # 本层的职责是「启动取材、执行前移交」，它在请求过程中会换掉执行材料；而任务对象
    # 工厂要求「本次执行用的对象由工厂产出、且各步骤对它动手」。两者叠在一起时，
    # 移交会把工厂刚产出的对象通向别处，`_execution_target` 的单一来源保证当场失效，
    # 而且失效是静默的（请求照常成功，只是护栏与工具装到了别处）。
    # **在装配期失败**：这种组合是部署配置错误，让它起不来比让它带着隐患跑要好。
    if getattr(inner, "task_agent_factory", None) is not None:
        raise ValueError(
            "技能中心代理不能包装配了任务对象工厂的处理器："
            "两者都要求独占本次执行的对象，叠加会让任务对象的执行目标不再是单一来源。"
            "请二选一，或把任务对象工厂配到技能中心代理之外的一层。"
        )
    return SkillHubProxyHandler(inner=inner, coordinator=coordinator)


__all__ = ["SkillHubProxyHandler", "wrap_with_skill_hub"]
