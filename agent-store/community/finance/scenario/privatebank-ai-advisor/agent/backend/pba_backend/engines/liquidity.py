# -*- coding: utf-8 -*-
"""流动性引擎（liquidity-2）转发壳。

L6 起真实实现随 Skill 分发，位于
``skills/SA06/liquidity-cashflow-stress/scripts/liquidity.py``；
本模块仅按旧模块名再导出全部符号，保证宿主与既有调用方 import 不变。
"""
from ._loader import load_engine, reexport, register_consumer

_IMPL = load_engine("liquidity-cashflow-stress", "liquidity.py")
reexport(_IMPL, globals())
register_consumer("liquidity-cashflow-stress", globals())
