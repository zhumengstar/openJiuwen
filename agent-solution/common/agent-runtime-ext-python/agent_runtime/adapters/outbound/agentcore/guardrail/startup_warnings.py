# coding: utf-8

"""护栏启动警告与探测（Feat-DFX-003b §9.1 / §4.4.2，判据 T30）。

## 它解决什么

详设 §9.1 钉死了四条启动警告的**字面**（用例断言它们），§4.4.2 钉死了「并行工具调用
开关为真」这一条的探法。四条警告的记录器名是 `agent_runtime.bootstrap.guardrail_wiring`
——**那是设计字面，不是模块路径**：本模块住在适配包里（安装器与装配层都要用，放进
bootstrap 会让适配层反向 import 装配层），所以这里显式取那个名字，并有一格判据断言
记录名，防止日后被 `__name__` 静默替换。

## 四条警告

| 条件 | 固定短语 | 由谁探 |
|---|---|---|
| 框架内置规则条数为零 | `内置规则条数为零` | 装配层（框架函数） |
| shell 解析后端不可用 | `解析后端缺失` | 装配层（调框架解析函数试探） |
| `deny` 规则含通配符 | `deny 规则含通配符` + 规则标识 | 装配层（配置段） |
| 并行工具调用开关为真 | `并行工具调用开关为真` | 安装器（目标智能体的配置） |

## 判定面（详设 §4.3.2、H5、T30 行）

- **告警**：`deny` 规则的模式串不以 `re:` 开头，且含 `*` 或 `?`。两条都是 agent-core 的
  **受限字符类**（`openjiuwen.harness.security.patterns.match_wildcard`：`*` 为受限字符类
  任意个、`?` 为受限字符类恰好一个），不是「任意字符」；`rm *` 对含非 ASCII、`=`、`,`、
  `@`、`+`、`~`、`*.log` 一类参数的命令**不命中**，落到默认动作。
- **不告警**：`re:` 前缀的规则走正则、不经受限字符类。前缀识别与 agent-core 一致
  （`tiered_policy._shell_pattern_matches`：`pattern.strip()` 后 `p.lower().startswith("re:")`），
  所以 ` RE:a*` 这种前导空白加大写的写法同样**不**告警。`re:.*` 是作者显式写的最宽拒绝，
  不是静默漏判。
- **不告警**：含 `[` 但无 `*`、`?` 的模式——`match_wildcard` 把 `[` 收在转义集合里，
  按字面处理，不构成受限字符类。
- **不改写模式串**：把通配符放宽成「任意字符」会同时放宽 `allow` 规则，那恰是受限字符类
  要防的注入面。写拒绝规则要穷尽危险写法的作者应使用 `re:` 前缀。

## 铁律

启动警告永远不许弄坏装配：任何探测异常都按「读不到/正常」处理，不向上抛。沿革见台账 NAR-0234。
"""

from __future__ import annotations

import logging
from typing import Any, Iterable, Mapping, Optional

#: 记录器名是详设 §9.1 钉死的字面（`agent_runtime.bootstrap.guardrail_wiring`），
#: **不随本模块的实际路径变化**。改它先改详设。
LOGGER_NAME = "agent_runtime.bootstrap.guardrail_wiring"

#: 四条警告的固定前缀（§9.1 第 1330 行）。
PREFIX = "护栏启动警告："

#: §4.4.2 要求并行开关那条警告指向 H2（§4.10）。
_H2_HINT = "（agent-core 缺陷 H2，见 §4.10：并行同轮共享跳过标志）"

# 记录器取的是**包根**下的设计字面名（`agent_runtime.bootstrap.guardrail_wiring`），
# 不是本模块名：详设 §9.1 把启动警告的记录器钉成了那个名字，用例断言它；本模块住在
# 适配包内而名字指向装配层，属于「统一注入一个固定记录名」的例外，故不用 `__name__`。
logger = logging.getLogger(LOGGER_NAME)


def warn_builtin_rules_absent() -> None:
    """内置规则条数为零（§9.1）。"""
    logger.warning("%s内置规则条数为零（tiered policy 无法覆盖配置）", PREFIX)


def warn_parse_backend_absent() -> None:
    """shell 解析后端不可用（§9.1）。

    `parse_shell_for_permission` 走 tree-sitter 解析；后端装不上时它回落到保守解析，
    返回的 `backend` 不是 `tree-sitter`。**回落里含「后端缺失」与「该命令解析失败」
    两种**，对部署检查而言都是「复杂命令只能保守处理」，与设计「解析后端缺失」的
    告警意图一致。
    """
    logger.warning("%s解析后端缺失（shell 命令只能保守解析）", PREFIX)


def warn_deny_rule_wildcard(rule_id: str) -> None:
    """`deny` 规则含通配符（§9.1，另点名规则标识）。"""
    logger.warning("%sdeny 规则含通配符：%s", PREFIX, rule_id)


def warn_parallel_tool_calls_on() -> None:
    """并行工具调用开关为真（§4.4.2）。"""
    logger.warning("%s并行工具调用开关为真%s", PREFIX, _H2_HINT)


# ── 探测（薄壳：判据桩化它们，变异也锚在这几行）────────────────────────────


def builtin_rule_count() -> Optional[int]:
    """框架内置规则条数；框架没这个口时返回 `None`（读不到就不告警）。"""
    try:
        from openjiuwen.harness.security.tiered_policy import (
            get_builtin_security_rules,
        )
    except Exception:  # pragma: no cover - 框架没有内置规则口
        return None
    try:
        return len(get_builtin_security_rules())
    except Exception:  # pragma: no cover - 防御：读规则失败不许弄坏装配
        return None


def parse_backend_available() -> Optional[bool]:
    """shell 解析后端可用性；读不到返回 `None`。

    探针命令取非空常量：空串会直接返回 `backend="fallback"`（`shell_ast.py` 的空命令
    短路），量到的就不是后端的真实状态。
    """
    try:
        from openjiuwen.harness.security.shell_ast import parse_shell_for_permission
    except Exception:  # pragma: no cover - 框架没有解析口
        return None
    try:
        return parse_shell_for_permission("ls").backend == "tree-sitter"
    except Exception:  # pragma: no cover - 防御
        return None


def path_guard_available() -> bool:
    """框架是否有路径防护模块（§4.3.3 的 F6 导入探测，摘要里报一项）。"""
    import importlib

    try:
        importlib.import_module("openjiuwen.harness.security.file_guard")
        return True
    except Exception:
        return False


def deny_wildcard_rule_ids(rules: Any) -> list[str]:
    """`deny` 且模式含受限字符类 `*` 或 `?` 的规则标识（详设 §4.3.2 第 713 行）。

    `re:` 前缀的规则不在此列——它走正则、不经受限字符类；前缀识别与 agent-core 一致
    （`tiered_policy._shell_pattern_matches`：去首尾空白后不分大小写认 `re:`）。
    含 `[` 而无 `*`/`?` 的也不在此列：`match_wildcard` 把 `[` 按字面转义。

    `rules` 既可能是「标识 → 规则对象」的映射（`GuardrailConfig.rules`），也可能是
    规则对象列表（宿主侧的写法）。两种都读，读不出标识时不点名具体规则。
    """
    out: list[str] = []
    entries: Iterable[tuple[str, Any]]
    if isinstance(rules, Mapping):
        entries = list(rules.items())
    elif isinstance(rules, (list, tuple)):
        entries = [(str(i), rule) for i, rule in enumerate(rules)]
    else:
        return out
    for rule_id, rule in entries:
        action = _attr(rule, "action")
        pattern = _attr(rule, "pattern")
        if action != "deny" or not isinstance(pattern, str):
            continue
        # `re:` 前缀识别照 agent-core（`_shell_pattern_matches`）：去首尾空白后不分大小写。
        if pattern.strip().lower().startswith("re:"):
            continue
        if "*" in pattern or "?" in pattern:
            out.append(str(rule_id))
    return out


def parallel_tool_calls_enabled(agent: Any) -> bool:
    """目标智能体的并行工具调用开关是否为真（§4.4.2：「能读到…且为真时」）。

    两处读法都由设计点名：`DeepAgent` 的 `deep_config`（公开属性）与 `ReActAgent`
    的配置（实例上是**私有** `_config`，框架没有公开读取口——这一读法由 T30 的一格
    钉格判据守着，框架改属性名即转红）。读不到按「假」处理，不告警、不抛。
    """
    if agent is None:
        return False
    deep_config = _attr(agent, "deep_config")
    if deep_config is not None:
        flag = _attr(deep_config, "parallel_tool_calls")
        if isinstance(flag, bool):
            return flag
    config = _attr(agent, "_config")  # 框架私有：ReActAgentConfig 挂在实例 `_config` 上
    flag = _attr(config, "parallel_tool_calls")
    return bool(flag) if isinstance(flag, bool) else False


def warn_parallel_tool_calls_if_enabled(agent: Any) -> None:
    """安装器在真实注册那一步调它（幂等返回不重发）。"""
    if parallel_tool_calls_enabled(agent):
        warn_parallel_tool_calls_on()


def _attr(obj: Any, name: str) -> Any:
    if obj is None:
        return None
    try:
        return getattr(obj, name, None)
    except Exception:  # pragma: no cover - 防御：属性读出抛异常时当作读不到
        return None
