# -*- coding: utf-8 -*-
"""另类资产估值引擎（valuation-2）转发壳。

L6 起真实实现随 Skill 分发，位于
``skills/SA05/alternative-asset-valuation/scripts/valuation.py``
（``alternative-asset-data-quality`` 通过 ``requires.engines`` 复用同一实现）；
本模块仅按旧模块名再导出全部符号，保证宿主与既有调用方 import 不变。
"""
from ._loader import load_engine, reexport, register_consumer

_IMPL = load_engine("alternative-asset-valuation", "valuation.py")
reexport(_IMPL, globals())
register_consumer("alternative-asset-valuation", globals())
