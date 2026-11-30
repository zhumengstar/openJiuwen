# coding: utf-8

"""捕获型权限引擎（Feat-DFX-003b §4.5 / 关键判断 D1 / D5 / D11）。

## 它解决什么

护栏判定全部留在 agent-core（`PermissionEngine`）；runtime 在出站适配层加一个**不改
放行/拒绝/请求确认结论**的适配子类，做框架没有的事：捕获判定结果（供 rail 取回做审计
与确认成形）、shell 工具名入口归一。`CL-07215cb91c2b` 不许 runtime 实现拦截判定，
但允许「仅通过实现宿主扩展点注入治理行为」；对该条的结论是**存在偏离**（附录 A 登记）。

**捕获（D5）**：子类覆写 `check_permission`，`await super()` 之后把
`(归一后的工具名, PermissionResult)` 写进模块级 `ContextVar` 并**原样返回**父类结果。
Rail 在父类返回后读取该记录（比对工具名、读毕即清），不重跑引擎、不改判定。设置与
读取在同一协程内完成，嵌套 `await` 不丢；并发双调用各自写各自的记录（用例钉住）。

**入口归一（D11）**：shell 工具名在调父类**前**归一——复用框架
`TOOL_NAME_ALIASES`（`exec_command → mcp_exec_command` 等），只补框架没有的
`execute_cmd → mcp_exec_command`。转换器（§4.3.5）已把作者面 shell 名展开成引擎名，
入口归一补的是「模型实际调用的工具名」（`execute_cmd`）这条路径：不归一则命令级
规则对 `execute_cmd` 完全不生效。

## 依赖

出站适配层依赖 agent-core（允许）：运行时 import `PermissionEngine` 作基类。判定逻辑
不在本件——本件只做捕获与归一，放行/拒绝/请求确认逐格与父类一致（属性判据 T52）。
沿革见台账 NAR-0229。
"""

from __future__ import annotations

from contextvars import ContextVar
from typing import Any, Mapping, Optional, Tuple

from openjiuwen.harness.rails.security.tool_security_rail import TOOL_NAME_ALIASES
from openjiuwen.harness.security.core import PermissionEngine
from openjiuwen.harness.security.models import PermissionResult

# shell 工具名入口归一表（§4.3.5 / D11）：复用框架 TOOL_NAME_ALIASES，只补框架缺的
# execute_cmd（模型在 edp-agent 里调用的 shell 工具名）。**这是导入时对框架表的快照**：
# 框架后续改表本表不跟随（可接受，详设 §4.3.5 只要求归一 5 名 shell 工具名）。
SHELL_TOOL_ALIASES: Mapping[str, str] = {
    **TOOL_NAME_ALIASES,
    "execute_cmd": "mcp_exec_command",
}

# 捕获型引擎把最近一次判定结果写进这个 ContextVar（D5）。值为
# (归一后的工具名, PermissionResult)；rail 读毕即清，防止上次调用残留。
_LAST_PERMISSION_RESULT: ContextVar[Optional[Tuple[str, PermissionResult]]] = ContextVar(
    "_dfx003b_last_permission_result", default=None
)

#: 失败关闭的拒绝文本（§4.5.5）：判定抛普通异常时经框架 skip-helper 落地的工具结果文本。
GUARDRAIL_EVALUATION_FAILED_TEXT = "[PERMISSION_DENIED] Guardrail evaluation failed"

# 白名单短路标记（§4.5.4/§4.5.6）：白名单钩子在引擎之前拒绝（不经引擎），引擎捕获
# 结果无命中串可辨；钩子拒绝时置此同任务 ContextVar 标记，rail 读标记定 SHORT_CIRCUIT_DENY。
_WHITELIST_REJECTED_VAR: "ContextVar[bool]" = ContextVar("guardrail_whitelist_rejected", default=False)


def set_whitelist_rejected(rejected: bool = True) -> None:
    """置白名单短路标记（钩子拒绝时调，同任务内生效）。"""
    _WHITELIST_REJECTED_VAR.set(rejected)


def is_whitelist_rejected() -> bool:
    """读白名单短路标记（rail 读，定 SHORT_CIRCUIT_DENY）。"""
    return _WHITELIST_REJECTED_VAR.get()


def normalize_shell_tool_name(tool_name: str) -> str:
    """入口归一（D11）：`execute_cmd`/`exec_command` 等归引擎认得的 `mcp_exec_command`。"""
    return SHELL_TOOL_ALIASES.get(tool_name, tool_name)


def captured_permission_result() -> Optional[Tuple[str, PermissionResult]]:
    """读最近一次捕获的判定结果（归一工具名, PermissionResult）；读毕调用方负责清。"""
    return _LAST_PERMISSION_RESULT.get()


def clear_captured_permission_result() -> None:
    """清捕获记录（rail 读毕调用，防止下次调用前读到上次的结果）。"""
    _LAST_PERMISSION_RESULT.set(None)


class CapturingPermissionEngine(PermissionEngine):
    """捕获型权限引擎：不改判定结论（T52），只捕获结果供 rail 读 + 入口归一。

    `__init__` 照父类签名透传（config/llm/model_name/workspace_root/trusted_dirs）；
    设计（§4.3.3 / §4.5）要求调父构造时传 workspace_root、llm=None、model_name=None、
    trusted_dirs=[]，本件照实透传、不补默认。
    """

    async def check_permission(
        self,
        tool_name: str,
        tool_args: Optional[Mapping[str, Any]],
    ) -> PermissionResult:
        """入口归一 + 捕获：调父类（判定全在父类）、把结果写 ContextVar、原样返回。

        调父类**前**先清捕获记录：只有成功路径覆盖写的话，异常/并发下上一次的
        记录会被当本次读（审计 #15）。`dict(tool_args or {})` 让「非 dict 的映射」
        绕过父类的非-dict 告警分支（可接受，父类对非-dict 也按 {} 处理）。
        """
        _LAST_PERMISSION_RESULT.set(None)
        normalized = normalize_shell_tool_name(tool_name)
        result = await super().check_permission(normalized, dict(tool_args or {}))
        _LAST_PERMISSION_RESULT.set((normalized, result))
        return result
