# coding: utf-8

"""作者面护栏配置 → agent-core 权限配置结构（Feat-DFX-003b §4.3.4／§4.3.5）。

## 它解决什么

作者的配置键名与形状按上游（`allowed-tools`、`defaults` 标量、`rules` 与
`file-guard` 用映射），而 agent-core 的权限引擎要的是另一套结构（`defaults: {"*":
级别}`、`rules` 列表元素含 `id`、`file_guard: {enabled, defaults, paths[]}`）。
上游用转换器转这件事（`CL-a681e044afc2`：配置结构由护栏侧定义、runtime 不另立）。
本件是它在无框架 Python 侧的对等物。

**鸭子类型、不构造**：本件只读作者配置的属性（`defaults`／`tools`／`rules`／
`file_guard`），不 `isinstance`、不构造数据类。标注指向端口层的
`ports.guardrail.GuardrailConfigView`（结构协议），**不引装配层的具体数据类**——
适配层比装配层内，反向 import 是依赖方向违规（arch 门禁 DEP-DIRECTION）。

## shell 工具名展开（§4.3.5）

引擎的 shell 工具集合只有 `{bash, mcp_exec_command, create_terminal}`；作者面有 5 名
（`bash`、`exec_command`、`execute_cmd`、`mcp_exec_command`、`create_terminal`）。
转换器把任一作者名展开为引擎认得的 3 名、不把别名写进引擎配置。**不得把
`exec_command`／`execute_cmd` 直接写进 `rules.*.tools`**：规则里一旦有引擎不认的名字，
整条规则因「工具类别不一致」被静默跳过（F4）。`tools` 基线里同一引擎名被多个别名以
不同动作写出时取最严（`deny` > `ask` > `allow`）。沿革见台账 NAR-0227。
"""

from __future__ import annotations

from typing import Any, Mapping, Sequence

from agent_runtime.ports.guardrail import ENGINE_SHELL_NAMES, SHELL_TOOL_NAMES, GuardrailConfigView

#: 作者面 shell 名 → 引擎认得的 shell 名（§4.3.5）。5 作者名 → 3 引擎名；
#: `exec_command` 与 `execute_cmd` 都归 `mcp_exec_command`（前者框架别名、后者 runtime 别名）。
#: 引擎认得的 shell 名的确定次序（展开产物顺序稳定，便于比对与日志）。
_ENGINE_SHELL_ORDER: tuple[str, ...] = tuple(sorted(ENGINE_SHELL_NAMES))

#: 动作严格度（取最严时排序）：`deny` 最严、`allow` 最松。
_ACTION_STRICTNESS: Mapping[str, int] = {"deny": 2, "ask": 1, "allow": 0}

#: 引擎面固定补齐字段（§4.3.4「固定补齐」）。
_FIXED_ENGINE_FIELDS: Mapping[str, Any] = {
    "schema": "tiered_policy",
    "permission_mode": "normal",
    "approval_overrides": [],
}


def expand_shell_names(names: Sequence[str]) -> tuple[str, ...]:
    """把作者面 shell 名序列展开为引擎认得的 shell 名序列（去重、保序）。

    非 shell 名（不在 5 名表内）原样保留——F4 已在数据类拦掉非 shell 名进规则，
    此处是防御性透传，不抛错。
    """
    seen: set[str] = set()
    out: list[str] = []
    for name in names:
        # **任一 shell 名展开为引擎认得的全部 shell 名**（详设 §4.3.5）：一对一映射时
        # 作者写 `bash` 只匹配引擎的 `bash`，LLM 用 `execute_cmd`（归一为 `mcp_exec_command`）执行
        # `rm -rf` 就查不到任何规则、落默认动作放行。沿革见台账 NAR-0228。
        targets = _ENGINE_SHELL_ORDER if name in SHELL_TOOL_NAMES else (name,)
        for engine in targets:
            if engine not in seen:
                seen.add(engine)
                out.append(engine)
    return tuple(out)


def _strictest(a: str, b: str) -> str:
    return a if _ACTION_STRICTNESS.get(a, -1) >= _ACTION_STRICTNESS.get(b, -1) else b


def _expand_tools_mapping(tools: Mapping[str, str]) -> dict[str, str]:
    """作者面 `tools` 映射 → 引擎面 `tools` 映射。

    shell 名展开到引擎名；同一引擎名被多个别名以不同动作写出时取最严（§4.3.5）。
    """
    expanded: dict[str, str] = {}
    for author_name, action in tools.items():
        targets = _ENGINE_SHELL_ORDER if author_name in SHELL_TOOL_NAMES else (author_name,)
        for engine in targets:
            existing = expanded.get(engine)
            expanded[engine] = action if existing is None else _strictest(existing, action)
    return expanded


def convert_guardrail_to_permission_config(config: "GuardrailConfigView") -> dict[str, Any]:
    """把作者面护栏配置转成 agent-core 的权限配置结构（§4.3.4 转换映射）。

    - `enabled` 恒写 `True`（总开关为假时根本不会走到转换）。
    - `defaults` 不写则不放该键（引擎只读 `"*"` 键；不写回落兜底请求确认）。
    - `tools` 展开为引擎名、同引擎名多别名取最严。
    - `rules` 保持声明顺序（映射插入序），`tools` 同样展开。
    - `file-guard` 标签丢弃、`path` 随条目带走；条目缺 `read`／`write` 取作者
      `defaults`（未写则 `ask`）显式写入；`exec` 轴不暴露为作者面字段。
    - `allowed-tools` 不进引擎（走场景钩子，§4.5.4）。
    - 固定补齐 `schema`／`permission_mode`／`approval_overrides`。
    """
    result: dict[str, Any] = {
        "enabled": True,
        **_FIXED_ENGINE_FIELDS,
    }
    defaults = getattr(config, "defaults", "") or ""
    if defaults:
        result["defaults"] = {"*": defaults}

    tools = getattr(config, "tools", None) or {}
    if tools:
        result["tools"] = _expand_tools_mapping(tools)

    rules = getattr(config, "rules", None) or {}
    if rules:
        result["rules"] = [
            {
                "id": rule_id,
                "pattern": rule.pattern,
                "action": rule.action,
                "tools": list(expand_shell_names(rule.tools)),
            }
            for rule_id, rule in rules.items()
        ]

    file_guard = getattr(config, "file_guard", None) or {}
    if file_guard:
        default_action = defaults or "ask"
        result["file_guard"] = {
            "enabled": True,
            # 作者 defaults 同时写 read/write/exec 三轴，使「未列出的路径走作者默认
            # 动作」，不落到框架原生缺省（那是请求确认且不隐式放行工作区，§4.3.3）。
            "defaults": {
                "read": default_action,
                "write": default_action,
                "exec": default_action,
            },
            "paths": [
                {
                    "path": entry.path,
                    "read": (entry.read or default_action),
                    "write": (entry.write or default_action),
                }
                for entry in file_guard.values()
            ],
        }
    return result
