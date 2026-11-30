# coding: utf-8

"""出站会话请求头全量透传（存量行为兼容补丁，`legacy-full` 模式，不改 `agent_runtime/`）。

## 为什么这段代码活在 `agent_runtime/` 之外

远端委派出站时，入站请求头随会话上下文发给远端。本体按上游核心仓口径缺省剔除 6 个敏感头
（`sensitive-excluded`），另给一个都不转的 `none`（详设 `Feat-Func-043b` §4.7）。存量 v0.1.1 把入站
请求头全量转发，含 `Authorization`、`Cookie`；依赖这一点的部署（远端靠这些头做下游鉴权）升级后要能原样
恢复。按「本体跟权威、兼容进补丁」，全量透传不进本体，由本补丁经本体的登记入口
`register_session_header_mode` 登记为 `legacy-full`。

## 缺省关

只导入本模块不改变任何行为。要恢复全量透传，两件事都要做：

1. 构建应用之前调用一次 `install()`（`create_a2a_app`，或在导入期就建应用的参考宿主模块
   `deploy/host_app.py` 被导入之前）；
2. 配置 `openjiuwen.service.a2a.remote_invocation.session_headers: legacy-full`。

只配第 2 条、没调 `install()`，应用构建时失败（E17），不会静默回落到缺省模式。`install()` 只能调一次：
本体拒绝同名重复登记，存量行为不能被后来的补丁悄悄改掉。
"""

from __future__ import annotations

from typing import Dict, Mapping

from agent_runtime.adapters.outbound.remote.session_headers import register_session_header_mode

#: 本补丁登记的模式名（详设 `Feat-Func-043b` §4.7 模式表第三行）。
MODE_NAME = "legacy-full"


def forward_all_headers(headers: Mapping[str, str]) -> Dict[str, str]:
    """存量行为：入站请求头原样全部转发。返回副本，会话快照本身不改。"""
    return dict(headers)


def install() -> None:
    """登记 `legacy-full` 模式。须在构建应用之前调用一次；重复调用抛 `ValueError`。"""
    register_session_header_mode(MODE_NAME, forward_all_headers)
