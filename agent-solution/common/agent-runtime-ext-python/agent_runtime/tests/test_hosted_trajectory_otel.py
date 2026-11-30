"""批一 OTel 装配进程一份 + 按实例轻量视图判据（§4.9；用例 T60/T105/T110）。

批一 OTel 装配（provider + 类级注册表 handler）进程只一份；批二把审计上报面写进
批一装配对象的单个 `tool_observer` 槽——N 实例共享一份装配对象会让后装配者覆盖
前者、审计落到最后装配实例的存储。故每实例持一份轻量视图：共享 provider 与
handler、各持 `tool_observer`；`TurnIndexSpanProcessor` 只向共享 provider 追加一次。
"""

from __future__ import annotations

from agent_runtime.adapters.outbound.trajectory.assembly import (
    TrajectoryAssembly,
    assemble,
)


class _Provider:
    """替身 provider：计数 `add_span_processor` 次数。"""

    def __init__(self) -> None:
        self.added = 0

    @property
    def tracer(self):
        return object()

    def add_span_processor(self, processor) -> None:
        self.added += 1

    @staticmethod
    def shutdown() -> None:
        return None


class _Observer:
    """记录型审计上报面：每收到一次工具调用审计就记一条。"""

    def __init__(self) -> None:
        self.calls: list[dict] = []

    def __call__(self, **kwargs) -> None:
        self.calls.append(kwargs)


class _Session:
    def __init__(self, session_id: str) -> None:
        self._sid = session_id

    def get_session_id(self) -> str:
        return self._sid


class _ToolCall:
    id = "call-1"


class _Inputs:
    tool_call = _ToolCall()
    tool_name = "execute_cmd"
    tool_args = "{'command': 'ls'}"


class _Ctx:
    """钩子入参的最小形态：只带 rail 判定与上报要读的几项。"""

    def __init__(self, session_id: str) -> None:
        self.session = _Session(session_id)
        self.inputs = _Inputs()


class _Handler:
    pass


# —— T60：视图各持 tool_observer，审计不串 ——


async def test_t60_views_own_observer_rail_no_cross():
    provider = _Provider()
    shared = TrajectoryAssembly(provider=provider, handler=_Handler())
    obs_a, obs_b = _Observer(), _Observer()
    view_a = shared.instance_view(obs_a)
    view_b = shared.instance_view(obs_b)
    # provider 共享（进程一份）
    assert view_a.provider is shared.provider
    assert view_b.provider is shared.provider
    # 视图各持自己的 tool_observer
    assert view_a.tool_observer is obs_a
    assert view_b.tool_observer is obs_b
    # 各自建的 rail 把自己的 observer 用在审计上报面上（审计不串）——看效果不看字段：
    # 让每个 rail 各走一次工具调用（before 记起点、after 上报），只有本视图的 observer 收到。
    rail_a = view_a.rail_factory("cid-a")
    rail_b = view_b.rail_factory("cid-b")
    assert rail_a is not None and rail_b is not None
    for rail, session_id in ((rail_a, "cid-a"), (rail_b, "cid-b")):
        ctx = _Ctx(session_id)
        await rail.before_tool_call(ctx)
        await rail.after_tool_call(ctx)
    assert len(obs_a.calls) == 1 and len(obs_b.calls) == 1, (obs_a.calls, obs_b.calls)
    assert obs_a.calls[0]["conversation_id"] == "cid-a", obs_a.calls[0]
    assert obs_b.calls[0]["conversation_id"] == "cid-b", obs_b.calls[0]
    assert obs_a.calls[0]["tool_name"] == "execute_cmd"


# —— T110：TurnIndexSpanProcessor 只加一次 ——


def test_t110_turn_index_span_processor_added_once():
    provider = _Provider()
    shared = TrajectoryAssembly(provider=provider, handler=_Handler())
    shared.instance_view(object())
    shared.instance_view(object())
    shared.instance_view(object())
    assert provider.added == 1


def test_t110_no_view_no_processor():
    """未建视图（批二缺席）时不向 provider 追加 processor。"""
    provider = _Provider()
    TrajectoryAssembly(provider=provider, handler=_Handler())
    assert provider.added == 0


# —— T105：装配进程一份（注册表单条、provider 一份） ——


def test_t105_assembly_process_single():
    from openjiuwen.core.session.tracer.tracer import TracerHandlerRegistry

    assembly = assemble(
        service_name="hosted-svc",
        service_instance_id="inst-1",
        protocol="http",
        endpoint="http://localhost:4318",
        headers={},
        timeout_s=1.0,
        sample_rate=1.0,
    )
    try:
        # 类级注册表：otel_agent 单条
        handlers = TracerHandlerRegistry.get_agent_handlers()
        assert list(handlers.keys()) == ["otel_agent"]
        # 两个实例视图共享同一 provider（一份、service.instance.id 一个）
        view_a = assembly.instance_view(object())
        view_b = assembly.instance_view(object())
        assert view_a.provider is view_b.provider is assembly.provider
        assert view_a.tracer is view_b.tracer
    finally:
        TracerHandlerRegistry.unregister_handler("otel_agent")
