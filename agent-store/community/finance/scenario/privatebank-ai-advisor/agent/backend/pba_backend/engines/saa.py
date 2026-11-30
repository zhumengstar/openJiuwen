# -*- coding: utf-8 -*-
"""战略配置 / 多期模拟引擎（saa-1 / saa-multiperiod-1）转发壳。

L6 起真实实现随 Skill 分发，位于
``skills/SA04/strategic-asset-allocation/scripts/saa.py``
（``goal-attainment-simulation`` 通过 ``requires.engines`` 复用同一实现）；
本模块仅按旧模块名再导出全部符号，保证宿主与既有调用方 import 不变。
"""
from ._loader import load_engine, reexport, register_consumer

_IMPL = load_engine("strategic-asset-allocation", "saa.py")
reexport(_IMPL, globals())
register_consumer("strategic-asset-allocation", globals())
