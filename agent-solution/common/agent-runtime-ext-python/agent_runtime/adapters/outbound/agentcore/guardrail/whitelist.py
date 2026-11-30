# coding: utf-8

"""`allowed-tools` 白名单场景钩子（Feat-DFX-003b §4.5.4）。

## 它解决什么

`allowed-tools` 不是引擎配置的一部分——白名单**只走场景钩子的拒绝路径**，
不改变引擎自身的层级判定（§4.5.4：上游的白名单钩子在通用 tiered 判定之前介入、
只拒绝、从不放行）。作者声明一个白名单后，清单之外的任何工具调用在进入引擎
tiered 判定之前就被拒掉。

**鸭子类型、不构造**：钩子只读 `PermissionSceneHookInput` 的
`tool_call`／`normalized_tool_name` 属性，不 `isinstance`、不构造框架数据类；
`PermissionSceneHookInput` 类型名经 `TYPE_CHECKING` 引，运行时不 import 框架。

## 判定（§4.5.4）

- **空清单＝不设限**：清单为空时钩子恒返回 `None`（放行），不拦任何工具。
- **展开后的清单**：白名单对 5 名 shell 工具名同样展开（§4.3.5），写了任一个，五个都在
  清单内。
- **判定先看原名，归一名只对 shell 族成立**：工具调用的原名（`tool_call.name`）在展开清单内
  即放行；原名不在清单内时，只有 5 名 shell 工具（`SHELL_TOOL_NAMES`）才继续比「框架归一名」
  （`normalized_tool_name`）与「原名经 `normalize_shell_tool_name` 归一后的名字」。**两条归一名
  比对必须一起限域**：框架在 `resolve_interrupt` 里用 `TOOL_NAME_ALIASES` 填 `normalized_tool_name`，
  而该表与 `SHELL_TOOL_ALIASES` 是同一张表的两个快照、含 `free_search → mcp_free_search` 等非
  shell 条目——只给 runtime 侧归一限域、留框架归一名对全族生效等于没修（清单写 `mcp_free_search`
  时框架把 `free_search` 归一成它，照样放行），这与「清单外即拒」相反。
- **shell 族为什么必须保留归一名比对**：框架的别名表只把 `exec_command` 归为
  `mcp_exec_command`、不认 `execute_cmd`，它到钩子时归一名就是它自己；只看原名时清单写 `bash`
  会拒掉 `execute_cmd`，五名同族只在作者写 `execute_cmd` 这一个方向成立。
- **拒绝文本用调用的原名**（模型看到的是它自己调用的名字）；句式照上游 `AllowedToolsGateRail`，
  上游把工具名折叠成 `bash`、本侧不折叠，差异登记 §13。**上游原文逐字对照**（详设
  L863／L1224）：`[PERMISSION_DENIED] Tool '<工具调用的原名>' is not in the allowed tools list.`
  ——本件除名字用调用的原名外逐字一致。
- **钩子只拒绝、从不放行**：在清单内（或空清单）返回 `None`，把判定交回引擎
  tiered 层级；只有清单之外才返回 `("reject", 文本)`。
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Awaitable, Callable, Optional, Tuple

from openjiuwen.harness.security.host import ToolPermissionHost

from agent_runtime.adapters.outbound.agentcore.guardrail.config_converter import (
    expand_shell_names,
)
from agent_runtime.adapters.outbound.agentcore.guardrail.engine import (
    normalize_shell_tool_name,
    set_whitelist_rejected,
)
from agent_runtime.ports.guardrail import SHELL_TOOL_NAMES

if TYPE_CHECKING:
    from openjiuwen.harness.security.host import PermissionSceneHookInput

#: 钩子类型别名（§4.5.4）：单一入参、异步、返回 `None`（交回引擎）或
#: `("reject", 文本)`（拒绝并附带 `tool_result`）。
AllowedToolsHook = Callable[
    ["PermissionSceneHookInput"], Awaitable[Optional[Tuple[str, ...]]]
]


def _original_tool_name(tool_call) -> str:
    """从 `tool_call` 取调用原名（框架侧 `tool_call.name`，§4.5.4 拒绝文本用它）。"""
    if tool_call is None:
        return ""
    return getattr(tool_call, "name", "") or ""


def make_allowed_tools_hook(allowed) -> AllowedToolsHook:
    """构造 `allowed-tools` 白名单钩子。

    `allowed` 是作者面工具名集合（`frozenset[str]` 或等价）；构造时展开为「原名 ∪ 引擎名」
    （§4.3.5：原名在展开后的清单内即视为在清单内；shell 族另接受归一名，见模块文档串）。空清单＝不设限。

    **必须是并集，不是替换**：转换器那边（`tools`／`rules[].tools`）只写引擎名，别名不得
    写进引擎配置；白名单不同——框架比对的是调用的原名（`execute_cmd`），作者写的也是原名。
    只留引擎名（`mcp_exec_command`）时，作者在清单里写了 `execute_cmd` 反而被自己配的
    白名单拒掉，清单内的工具一次都跑不了。沿革见台账 NAR-0235。
    """
    author_names = frozenset(allowed)
    expanded = author_names | frozenset(expand_shell_names(tuple(author_names)))

    async def hook(scene_input: "PermissionSceneHookInput") -> Optional[Tuple[str, ...]]:
        if not expanded:
            return None
        original = _original_tool_name(getattr(scene_input, "tool_call", None))
        normalized = getattr(scene_input, "normalized_tool_name", "") or ""
        if original in expanded:
            return None
        # 归一名比对（框架归一名与 runtime 侧 shell 归一名）**只对 shell 族**成立（见模块
        # 文档串「判定」）。两条归一路径必须一起限域：`TOOL_NAME_ALIASES`/`SHELL_TOOL_ALIASES`
        # 是同一张表的快照，含 `free_search → mcp_free_search` 等非 shell 条目，而框架在
        # `resolve_interrupt` 里就是用这张表填 `normalized_tool_name` 的——只给 runtime 侧归一
        # 限域、留框架归一名对全族生效，等于没修：清单写 `mcp_free_search` 时框架把
        # `free_search` 归一成它，框架归一名这一路照样放行。
        if original in SHELL_TOOL_NAMES and (
            normalized in expanded or normalize_shell_tool_name(original) in expanded
        ):
            return None
        shown = original or normalized
        # §4.5.6：白名单拒绝不经引擎，置同任务标记供 rail 定 SHORT_CIRCUIT_DENY。
        set_whitelist_rejected(True)
        return (
            "reject",
            f"[PERMISSION_DENIED] Tool '{shown}' is not in the allowed tools list.",
        )

    return hook


def build_whitelist_host(allowed):
    """把白名单钩子挂进宿主扩展点，返回**只设场景钩子**的 `ToolPermissionHost`（§4.5.4/§811）。

    **为什么必须有这一步**：agent-core 静默忽略 `allowed_tools`（§2.2 第 92 行），白名单
    唯一的执行通道是场景钩子（`PermissionSceneHookInput` → 拒绝或 `None`）。钩子写对了却没人
    挂进 host 时，父类拿到的是缺省 `ToolPermissionHost()`（`tool_security_rail.py` 的
    `self._host = host or ToolPermissionHost()`），钩子永不执行——白名单在生产上等于没配。

    **只设场景钩子**（详设 §811 的不设清单，逐条都是安全后果）：写盘路径
    `permission_yaml_path`、持久化回调 `persist_allow_rule`（会让「永久记住」生效并影响同一
    Rail 实例的所有会话）、协程内确认回调 `request_permission_confirmation`（在工具调用协程
    里等待用户，绕开挂起与恢复）、检查开关 `tool_permission_checks_active`（返回假会连拒绝
    一起放行）、快照回调 `get_permissions_snapshot`（热同步）；`resolve_workspace_dir` 也不用
    （附录 B，工作区根在引擎构造参数里）。

    `allowed` 为空时钩子恒返回 `None`（§4.5.4「空清单＝不设限」），行为与不传 host 等价，
    故恒传同一个对象——少一条「配了却忘了挂」的分支。
    """
    return ToolPermissionHost(permission_scene_hook=make_allowed_tools_hook(allowed))
