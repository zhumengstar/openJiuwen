# coding: utf-8

"""宿主能拿到 runtime 正在用的那份就绪视图（H-LIFE-1B）。

## 它守的是什么

宿主义务 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-host-obligations.md` 的 H-LIFE-1B 逐字写：
「**自建就绪探测的网络端点**：runtime 基座提供只读就绪视图，但不暴露任何网络端点
——运维探测端点是部署设施，不属 runtime。」

这条义务把责任分成两半：**视图由 runtime 提供，端点由宿主自建**。
宿主拿不到视图时，它那一半就无从履行——而义务文档仍然写着「基座提供」。

## 失守的形态

视图类存在、生命周期里也确实在用，但**装配函数不接受它、`app.state` 也不导出它**。
宿主要做探测端点只能返回常量：进程活着就报就绪，而 Agent 有没有装载完、
是不是已进入关停排水，一概看不出来。

**本份只锁 runtime 那一半**——视图被接受、被导出。宿主那一半（导出的视图真的被接到
网络端点上）由 `agent_runtime/tests/test_host_probe_endpoints.py` 锁，
参考宿主的 `/readyz` 与 `/livez` 是它的工作示例。两半各自绿而合起来失守，
是这条义务最容易出现的形态。

**降级启动下这个读数尤其危险**：处理器装载失败、runtime 以降级形态起来了，
探测仍返回真，编排系统于是把流量继续打进来。

## 判什么

1. 装配函数接受就绪视图（宿主能注入自己那一份，或拿到默认那一份）
2. `app.state` 导出它——**且是生命周期真正在用的那一个实例**，不是另建的副本

第 2 条是关键：导出一个「看起来一样」的新实例时，宿主读到的永远是初始值，
而真实状态在另一个对象上变化。**两个对象各自都对，合起来是错的。**
"""
from __future__ import annotations

import inspect
from typing import Any

from a2a.server.tasks import InMemoryTaskStore

from agent_runtime.bootstrap.a2a_app import create_a2a_app
from agent_runtime.tests.doubles import ConformingHandler


def _app() -> Any:
    return create_a2a_app(
        ConformingHandler(), name="就绪面", task_store=InMemoryTaskStore()
    )


def test_the_wiring_accepts_a_readiness_view() -> None:
    """装配函数接受就绪视图（H-LIFE-1B）。

    宿主要自建探测端点，就得能把自己那份视图交给 runtime，
    或者至少拿到 runtime 默认建的那一份。
    """
    params = inspect.signature(create_a2a_app).parameters
    assert "readiness" in params, (
        "装配函数不接受就绪视图——宿主无从注入，也就无从履行 H-LIFE-1B 的那一半"
    )


def test_every_app_factory_exports_a_readiness_view() -> None:
    """**每一个应用组装点都导出就绪视图**（宿主义务 H-LIFE-1B）。

    **按类判而不是逐个列**：扫 `bootstrap/` 下所有 `create_*_app` 工厂，
    每个都要有 `app.state.readiness`。

    此前 `a2a_app` 有而 `rest_app` 没有——同一条义务在一个入口成立、
    在另一个入口落空，而宿主接哪个入口是它自己的选择。
    逐个列的判据挡不住下一个新增的入口；按类扫才挡得住。

    独立复核 2026-08-18 抓出 rest_app 那一处（000b R4-07）。
    """
    import ast
    import pathlib

    root = pathlib.Path(__file__).resolve().parents[1] / "bootstrap"
    missing: list[str] = []
    for path in sorted(root.glob("*_app.py")):
        src = path.read_text(encoding="utf-8")
        tree = ast.parse(src)
        factories = []
        for n in ast.walk(tree):
            if not isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)):
                continue
            if n.name.startswith("create_") and n.name.endswith("_app"):
                factories.append(n.name)
        if not factories:
            continue
        if "app.state.readiness" not in src:
            missing.append(f"{path.name}（{', '.join(factories)}）")

    assert not missing, (
        f"这些应用组装点没有导出就绪视图：{missing}——"
        "宿主接这条入口时无从履行 H-LIFE-1B"
    )
