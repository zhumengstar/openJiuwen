# coding: utf-8

"""宿主扩展点接线（Feat-DFX-003b §4.5.4 / §811 / 附录 B，判据 T51）。

**期望值只从详设与框架类取**：§811 规定 `GuardedPermissionRail` 的 `host` 形参「只设场景
钩子」，并逐条列出不设的五项；附录 B 的 B.3 表还写明 `resolve_workspace_dir` 不用。
字段的缺省值一律从框架 `ToolPermissionHost` 自己读（`dataclasses.fields`），不手写。

**这一组判据抓的缺口**：钩子工厂本身早就写对、单测也覆盖了（`test_guardrail_whitelist.py`
直调钩子），但**生产装配从不构造 host**——父类 `PermissionInterruptRail.__init__` 在
`host` 为 `None` 时给的是缺省 `ToolPermissionHost()`，场景钩子是 `None`，永不执行；
agent-core 又静默忽略 `allowed_tools`（§2.2 第 92 行），于是白名单在生产上等于没配。
判据既断言「属性上只设场景钩子」，也断言「行为上清单外的调用被拒」。

**这组判据必须能红**：把 `host=host` 改回不传、给 host 多设一项回调、或让装配把空清单
传成钩子恒放行，都会让某条判据转红。
"""
from __future__ import annotations

import asyncio
import dataclasses
import inspect
from types import SimpleNamespace
from typing import Any

from agent_runtime.bootstrap.config import guardrail_wiring
from agent_runtime.tests.doubles import RecordingAuditSink
from agent_runtime.tests.test_guardrail_wiring import _FakeConfig

#: §811 明确**不设**的五项（安全后果逐条写在详设里），加上附录 B 说「不用」的
#: `resolve_workspace_dir`。除场景钩子外，其余七个字段都必须保持框架缺省。
_NOT_SET = (
    "permission_yaml_path",
    "persist_allow_rule",
    "request_permission_confirmation",
    "tool_permission_checks_active",
    "get_permissions_snapshot",
    "resolve_workspace_dir",
)


def _wiring(*, allowed_tools=(), monkeypatch=None):
    if monkeypatch is not None:
        # 两条框架探测结果与本判据无关，桩掉以免旁证干扰。
        from agent_runtime.adapters.outbound.agentcore.guardrail import startup_warnings

        monkeypatch.setattr(startup_warnings, "builtin_rule_count", lambda: 5)
        monkeypatch.setattr(startup_warnings, "parse_backend_available", lambda: True)
    config = _FakeConfig(enabled=True, allowed_tools=tuple(allowed_tools))
    return guardrail_wiring.build_guardrail_wiring(config, audit_sink=RecordingAuditSink())


def _host_handed_to_the_rail(monkeypatch, *, allowed_tools=()):
    """装配交给 rail 构造的 `host` 形参——经构造入口观察，不读父类存放它的私有属性。

    装配点按模块级名字 `guardrail_wiring.GuardedPermissionRail` 构造 rail：这里把该名字换成
    「记下 `host` 形参、再原样构造真 rail」的包装，装配产物不变。返回（装配出的 rail，
    装配交出的全部 `host` 形参）。框架把这个形参原样存下（`host or ToolPermissionHost()`）
    这一前提由下面的钉格判据守着。
    """
    real_rail = guardrail_wiring.GuardedPermissionRail
    handed: list = []

    def _recording_rail(*args: Any, **kwargs: Any) -> Any:
        handed.append(kwargs.get("host"))
        return real_rail(*args, **kwargs)

    monkeypatch.setattr(guardrail_wiring, "GuardedPermissionRail", _recording_rail)
    rail = _wiring(allowed_tools=allowed_tools, monkeypatch=monkeypatch).installer.rail
    assert isinstance(rail, real_rail), f"装配产物不是真 rail：{type(rail).__name__}"
    assert len(handed) == 1, f"装配应恰好构造一条 rail，实际 {len(handed)} 条"
    return rail, handed[0]


def _tool_call(name: str):
    return SimpleNamespace(name=name, id="call-1", arguments={"q": "x"}, args={"q": "x"})


def _ctx(tool_call):
    return SimpleNamespace(
        inputs=SimpleNamespace(
            tool_call=tool_call, tool_name=tool_call.name, tool_args=tool_call.arguments
        )
    )


def _run(coro):
    return asyncio.run(coro)


# ── 属性判据 ────────────────────────────────────────────────────────────────


def test_the_rail_gets_a_host_at_all(monkeypatch) -> None:
    """装配必须把 host 交给 rail——不传时父类给缺省 host，场景钩子为 None（缺口本体）。"""
    from openjiuwen.harness.security.host import ToolPermissionHost

    _rail, host = _host_handed_to_the_rail(monkeypatch, allowed_tools=("read_file",))

    assert isinstance(host, ToolPermissionHost), (
        f"rail 上的宿主扩展点不是 ToolPermissionHost：{type(host).__name__}"
    )
    assert host.permission_scene_hook is not None, "场景钩子没挂上，白名单不会生效"


def test_the_host_sets_only_the_scene_hook(monkeypatch) -> None:
    """§811：`host` 只设场景钩子；其余字段保持框架缺省（缺省值从框架类读，不手写）。"""
    _rail, host = _host_handed_to_the_rail(monkeypatch, allowed_tools=("read_file",))

    fields = {f.name: f for f in dataclasses.fields(type(host))}
    for name in _NOT_SET:
        assert name in fields, f"框架 ToolPermissionHost 不再有字段 {name}，本判据需重审"
        default = fields[name].default
        actual = getattr(host, name)
        assert actual == default, (
            f"host 设了 §811 明确不设的 {name}={actual!r}（框架缺省 {default!r}）"
        )
    non_default = [
        f.name
        for f in dataclasses.fields(type(host))
        if getattr(host, f.name) != f.default and f.default != dataclasses.MISSING
    ]
    assert non_default == ["permission_scene_hook"], (
        f"host 只应设场景钩子，实际还设了 {non_default}"
    )


def test_the_framework_private_host_attribute_and_call_site_are_pinned() -> None:
    """钉格：父类 `host` 的存名与「解析路径先调场景钩子」两处框架事实。

    本仓的属性判据经构造形参观察 host，成立的前提是框架把这个形参原样存下；钩子在引擎
    之前被调用也只能靠读源码确认。框架改这两处任何一处的形状/名字，本判据转红提醒重审
    （不是静默失效）。
    """
    from openjiuwen.harness.rails.security.tool_security_rail import (
        PermissionInterruptRail,
    )

    init_src = inspect.getsource(PermissionInterruptRail.__init__)
    assert "self._host = host or ToolPermissionHost()" in init_src, (
        "框架不再用 `host or ToolPermissionHost()` 存宿主扩展点，本仓的 host 接线需重审"
    )
    hook_src = inspect.getsource(PermissionInterruptRail)
    assert "self._host.permission_scene_hook(" in hook_src, (
        "框架的解析路径不再调用场景钩子，白名单机制的前提已变"
    )


# ── 行为判据：装配产物真的拦得住 ────────────────────────────────────────────


def test_a_tool_outside_the_whitelist_is_rejected_through_the_real_rail(monkeypatch) -> None:
    """装配出的真 rail，走父类解析路径：清单外的工具被拒，文本用调用原名（§4.5.4）。

    拒绝发生在引擎之前（白名单短路），故断言文本而不只是「是个拒绝」。
    """
    rail = _wiring(allowed_tools=("read_file",), monkeypatch=monkeypatch).installer.rail
    tool_call = _tool_call("mcp_free_search")

    decision = _run(rail.resolve_interrupt(_ctx(tool_call), tool_call, None, None))

    text = getattr(decision, "tool_result", "")
    assert "is not in the allowed tools list" in str(text), (
        f"清单外调用没有被白名单拒掉：{decision!r}"
    )
    assert "mcp_free_search" in str(text), f"拒绝文本没用调用原名：{text}"


def test_a_tool_inside_the_whitelist_falls_through_to_the_engine(monkeypatch) -> None:
    """清单内的工具不被白名单拦（钩子只拒绝、从不放行，判定交回引擎）。"""
    rail = _wiring(allowed_tools=("read_file",), monkeypatch=monkeypatch).installer.rail
    tool_call = _tool_call("read_file")

    decision = _run(rail.resolve_interrupt(_ctx(tool_call), tool_call, None, None))

    text = str(getattr(decision, "tool_result", ""))
    assert "is not in the allowed tools list" not in text, (
        f"清单内的工具被白名单误拒：{decision!r}"
    )


def test_an_empty_whitelist_imposes_no_limit(monkeypatch) -> None:
    """空清单＝不设限（§4.5.4）：任何工具都不被白名单拒。"""
    rail = _wiring(allowed_tools=(), monkeypatch=monkeypatch).installer.rail
    tool_call = _tool_call("mcp_free_search")

    decision = _run(rail.resolve_interrupt(_ctx(tool_call), tool_call, None, None))

    text = str(getattr(decision, "tool_result", ""))
    assert "is not in the allowed tools list" not in text, (
        f"空清单仍拦了工具：{decision!r}"
    )


# ── 附录 B 的签名一致性（C18）──────────────────────────────────────────────


def test_appendix_b_signatures_still_match_the_code() -> None:
    """附录 B 的 B.2/B.3 签名与框架一致（全关键字、六字段、四参）。"""
    from openjiuwen.harness.security.factory import build_permission_interrupt_rail
    from openjiuwen.harness.security.host import PermissionSceneHookInput

    factory = inspect.signature(build_permission_interrupt_rail)
    assert list(factory.parameters) == [
        "permissions",
        "llm",
        "model_name",
        "engine",
        "host",
        "workspace_root",
    ], f"附录 B 记的工厂参数集变了：{list(factory.parameters)}"
    assert all(
        p.kind is inspect.Parameter.KEYWORD_ONLY for p in factory.parameters.values()
    ), "附录 B 记的是全关键字参数，框架已改成位置参数"

    scene_fields = list(inspect.signature(PermissionSceneHookInput).parameters)
    assert scene_fields == [
        "ctx",
        "tool_call",
        "user_input",
        "normalized_tool_name",
        "tool_args",
        "engine",
    ], f"场景钩子入参的六字段变了：{scene_fields}"

    from openjiuwen.harness.rails.security.tool_security_rail import (
        PermissionInterruptRail,
    )

    resolve = inspect.signature(PermissionInterruptRail.resolve_interrupt)
    assert list(resolve.parameters)[:5] == [
        "self",
        "ctx",
        "tool_call",
        "user_input",
        "auto_confirm_config",
    ], f"resolve_interrupt 的签名变了：{list(resolve.parameters)}"
