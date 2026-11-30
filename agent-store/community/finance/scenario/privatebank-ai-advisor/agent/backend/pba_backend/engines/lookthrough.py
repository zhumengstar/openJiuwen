# -*- coding: utf-8 -*-
"""持仓穿透引擎（lookthrough-1）转发壳。

L6 起真实实现随 Skill 分发，位于
``skills/SA02/portfolio-holdings-lookthrough/scripts/lookthrough.py``；
本模块仅按旧模块名再导出全部符号，保证宿主与既有调用方 import 不变。
"""
from ._loader import load_engine, reexport, register_consumer

_IMPL = load_engine("portfolio-holdings-lookthrough", "lookthrough.py")
reexport(_IMPL, globals())
register_consumer("portfolio-holdings-lookthrough", globals())
