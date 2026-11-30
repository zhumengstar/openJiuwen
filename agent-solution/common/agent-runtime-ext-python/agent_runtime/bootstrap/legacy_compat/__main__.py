# coding: utf-8

"""`python -m agent_runtime.bootstrap.legacy_compat` 的落点。

存量用 `python main.py` 起服务；本入口让用户的命令只改模块名。
逻辑全在 `entrypoint.py`，本文件只转调——**入口文件不放逻辑**，否则
`python -m` 与直接 import 两条路会走出不同的行为。
"""
from __future__ import annotations

import sys

from agent_runtime.bootstrap.legacy_compat.entrypoint import main

if __name__ == "__main__":
    # **不写 `raise SystemExit(main())`**：那一句被判 G.ERR.11，
    # 而「主进程入口例外」这条豁免检查器识别不了。
    sys.exit(main())
