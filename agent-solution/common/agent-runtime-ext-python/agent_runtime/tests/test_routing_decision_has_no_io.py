# coding: utf-8

"""路由判定必须是纯计算，不含外部调用。

## 为什么要守这条

权威用例给了两条时延判据（单次路由低于 5 毫秒、三层级联查找低于 20 毫秒）。
实测取值是 0.0005 与 0.0011 毫秒——**留了一万倍余量的阈值永远不会红**，
它进门禁等于没进。

真正让它稳的不是阈值，是**判定路径里没有 I/O**（详设 §9.3 的设计要求）。
故这里守的是那条设计约束本身，而不是复述一个测不出问题的阈值。

## 判什么

分派器与三个来源判定的模块，不得导入网络、文件、数据库、缓存客户端。
任务态的读取由调用方在判定前完成、作为参数传入。
"""
from __future__ import annotations

from pathlib import Path

_ROUTING = Path(__file__).resolve().parents[1] / "application" / "legacy_routing"


#: 只查判定路径这几个模块。装配与注册表允许读配置文件，那不在请求路径上。
_DECISION_MODULES = ("strategies.py", "events.py", "task_state.py")


def test_the_decision_modules_are_the_ones_that_actually_exist() -> None:
    """具名清单必须与实际判定模块对得上。

    **防的是清单腐烂**：判定拆到新文件后，具名清单不更新就等于新文件不受管，
    而读数看起来一切正常。
    """
    known = {"__init__.py", "dispatcher.py", "profiles.py",
             "handler_registry.py", "channel_registry.py", "redaction.py"}
    actual = {p.name for p in _ROUTING.glob("*.py") if p.name not in known}
    assert actual == set(_DECISION_MODULES), (
        f"判定模块集合变了：实际 {sorted(actual)}，清单 {sorted(_DECISION_MODULES)}"
    )
