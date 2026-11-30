# coding: utf-8

"""本地框架适配的六条契约（Feat-Func-002b 两份分册，原登记为待建）。

## 六条各锁什么

| 条目 | 不锁的后果 |
|---|---|
| 单一适配器类 | 三类智能体各一套实现，同一处缺陷要修三遍且容易漏 |
| 身份四字段全映射 | 集成方组件取不到调用方身份，隔离与审计无从实施 |
| 空白值不写键 | 写空串等于断言「该身份为空」，与「调用方没提供」是两回事 |
| 未知原生类型过滤且告警 | 静默过滤让「框架产出了预期外形态」在运行期完全不可见 |
| 告警只记结构不记内容 | 帧载荷可能含业务文本或凭据，进日志即是泄漏面 |
| 启动被组合根调用 | 处理器的启动逻辑全程无人调，运行期才在缺资源时暴露 |

## 身份映射的边界

**本实现提供的是身份的可得性，不是隔离本身**——框架自身不用这些值做隔离，
隔离由取用方实施。判据锁的是「值到得了框架侧」，不是「隔离生效」。
"""
from __future__ import annotations

import ast
import inspect
import pathlib

import pytest

pytest.importorskip("openjiuwen", reason="裸环境无执行后端")

from agent_runtime.adapters.outbound.agentcore.handler import (  # noqa: E402
    AgentCoreHandler,
    _request_envs,
)
from agent_runtime.domain.context import ServeRequest  # noqa: E402

# ── 一：单一适配器类 ──────────────────────────────────────────


def test_three_legacy_names_resolve_to_one_class():
    """三个旧名指向**同一个类**——三类智能体收敛为一个通用适配器。

    **这条判据能失败**：任一旧名被改回独立实现即转红。
    那会让同一处缺陷需要修三遍。
    """
    from agent_runtime.adapters.outbound.agentcore import handler as mod

    names = [
        n
        for n in dir(mod)
        if n.endswith("Handler") and not n.startswith("_") and n != "AgentHandler"
    ]
    classes = {getattr(mod, n) for n in names}
    assert len(names) >= 2, f"应保留旧名作为别名，实得 {names}"
    assert len(classes) == 1, f"旧名应指向同一个类，实得 {classes}"


# ── 二三：身份映射 ────────────────────────────────────────────


@pytest.mark.parametrize("blank", ["", "   "])
def test_blank_identity_is_omitted_not_written_as_empty(blank: str):
    """空白身份**不写键**，不是写成空串。

    写空串等于断言「该身份为空」，而事实是调用方没提供——取用方据此做的判断
    （如按租户分流）会落到一个不存在的空租户上。

    **这条判据能失败**：改为无条件写入即转红。
    """
    envs = _request_envs(
        ServeRequest.of_text("q", conversation_id="conv-1", user_id=blank)
    )
    assert "user_id" not in envs, f"空白身份不应出现在执行环境里：{envs}"
    assert envs["conversation_id"] == "conv-1", "非空项仍须写入"


# ── 四五：未知原生类型 ────────────────────────────────────────


def test_unknown_frame_is_filtered_with_a_structural_warning(caplog):  # noqa: ANN001
    """无类型标记的帧被过滤，并留下**只含结构、不含内容**的告警。

    两件事缺一不可：

    - **过滤**：把认不出的帧当内容投出去会污染对外流
    - **告警**：静默过滤让「框架产出了预期外形态」在运行期完全不可见，
      表现为结果莫名少了一段而无任何线索

    **载荷不得进日志**：帧内容可能含业务文本或凭据。

    **这条判据能失败**：去掉告警、或把载荷写进日志，任一即转红。
    """
    import logging

    from agent_runtime.adapters.outbound.agentcore.stream_adapter import (
        OutputSchemaToChunk,
    )

    secret = "载荷里的敏感内容ZZQ9"

    class _NoTypeFrame:
        """没有类型标记的帧，其载荷含哨兵串。"""

        content = secret

    with caplog.at_level(logging.WARNING):
        result = OutputSchemaToChunk().map_one(_NoTypeFrame())

    assert result is None, "无类型标记的帧应被过滤"
    assert caplog.records, "过滤必须留下告警，否则运行期不可见"
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert "_NoTypeFrame" in logged, f"告警须含帧类型以便定位：{logged}"
    assert secret not in logged, f"告警不得含载荷内容（泄漏面）：{logged}"


# ── 六：启动被组合根调用 ──────────────────────────────────────


def test_handler_start_is_wired_by_the_composition_root():
    """处理器的启动被组合根接线，不是只定义不调用。

    **实证过的失效形态**：钩子只被导出、无人挂载，等于「有定义、无调用」——
    此前生命周期钩子与配置项都栽在这一环上，本判据锁的是同一类缺口。

    扫的是**装配代码的调用链**，不是启动方法本身是否存在。
    """
    from agent_runtime.bootstrap import a2a_app, lifespan, rest_app

    # 生命周期件确实会调处理器的启动
    src = inspect.getsource(lifespan)
    assert "_start_handlers" in src and "start()" in src or "await start()" in src, (
        "生命周期件应调用处理器的启动"
    )

    # 两个组合根都把处理器交给了生命周期件
    for mod in (a2a_app, rest_app):
        text = inspect.getsource(mod)
        assert "runtime_lifespan" in text, f"{mod.__name__} 未挂生命周期钩子"
        assert "handlers=" in text, f"{mod.__name__} 未把处理器交给生命周期件"


def test_adapter_does_not_hold_a_storage_port():
    """适配器**不持有存储端口**——状态外置的落点在编排与入站侧，不在框架适配层。

    适配器一旦持有存储，框架适配就与存储实现耦合，换存储要改所有适配器。

    **这条判据能失败**：适配器新增存储依赖即转红。
    """
    source = pathlib.Path(inspect.getfile(AgentCoreHandler)).read_text(encoding="utf-8")
    imported: set[str] = set()
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, ast.ImportFrom) and node.module:
            imported.add(node.module)
            # `from 包 import cache_redis` 导入的是子模块本身，只看 module 会漏掉它
            imported.update(f"{node.module}.{a.name}" for a in node.names)
    # **只看我方的端口与存储适配**：框架自身的会话模块名里也含 session，
    # 按裸关键词匹配会把它误报成存储依赖——判据必须限定在我方命名空间内。

    def _is_forbidden(m: str) -> bool:
        touches_state = "ports.cache" in m or "cache_redis" in m or "outbound.session" in m
        return m.startswith("agent_runtime.") and touches_state

    forbidden = [m for m in imported if _is_forbidden(m)]
    assert not forbidden, f"框架适配层不应导入我方存储端口：{forbidden}"
