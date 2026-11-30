# coding: utf-8

"""`allowed-tools` 白名单场景钩子判据（Feat-DFX-003b §4.5.4）。

## 判什么

`make_allowed_tools_hook` 只拒绝、从不放行：空清单＝不设限（恒 `None`）；清单内
（原名在展开清单，或 shell 族的归一名在展开清单）＝`None`（交回引擎 tiered）；清单外＝
`("reject", 文本)`、拒绝文本用调用原名。白名单对 5 名 shell 工具名同样展开（§4.3.5）：作者写
`execute_cmd`、框架归一出 `mcp_exec_command` 时，后者也算在清单内。**归一名比对仅对 shell 族
成立**（#498）：非 shell 别名（`free_search → mcp_free_search`）不得靠归一名进清单。

## 期望值来源

§4.5.4（空清单＝空钩子、判定同时看原名与归一名、拒绝文本用原名、只拒绝不放行）；
§4.3.5 shell 名展开。钩子入参用鸭子类型替身（带 `tool_call`／`normalized_tool_name`
两个属性），不 import、不构造框架 `PermissionSceneHookInput`。
"""

from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest

from agent_runtime.adapters.outbound.agentcore.guardrail.whitelist import (
    make_allowed_tools_hook,
)


def _scene_input(original: str, normalized: str):
    """钩子入参的鸭子类型替身（只需 tool_call.name 与 normalized_tool_name）。"""
    return SimpleNamespace(tool_call=SimpleNamespace(name=original), normalized_tool_name=normalized)


def _call(hook, original: str, normalized: str):
    return asyncio.run(hook(_scene_input(original, normalized)))


# ── T31：空清单＝不设限（恒放行）─────────────────────────────


def test_empty_list_never_restricts():
    hook = make_allowed_tools_hook(frozenset())
    assert _call(hook, "bash", "bash") is None
    assert _call(hook, "read_file", "read_file") is None
    assert _call(hook, "create_terminal", "create_terminal") is None


# ── T32：清单内（原名或归一名任一命中）＝放行 ─────────────────


def test_in_list_by_original_name_passes():
    hook = make_allowed_tools_hook(frozenset({"bash"}))
    assert _call(hook, "bash", "bash") is None


def test_in_list_by_normalized_name_passes():
    hook = make_allowed_tools_hook(frozenset({"mcp_exec_command"}))
    # 原名 exec_command 不在清单，但框架归一名 mcp_exec_command 在 → 放行。入参对取框架真实
    # 会给的形态：框架别名表只把 exec_command 归为 mcp_exec_command（execute_cmd 见下面五名一格）。
    assert _call(hook, "exec_command", "mcp_exec_command") is None


# ── T32：清单外＝拒绝，拒绝文本用原名 ────────────────────────


def test_out_of_list_rejects_with_original_name():
    hook = make_allowed_tools_hook(frozenset({"bash"}))
    result = _call(hook, "read_file", "read_file")
    assert result is not None and result[0] == "reject"
    # 拒绝文本用调用的原名（read_file），不折叠成 bash。
    assert "read_file" in result[1] and "[PERMISSION_DENIED]" in result[1]


def test_out_of_list_rejects_when_only_original_in_list_is_different():
    # 清单里只有非 shell 工具：shell 工具不在清单内即拒（shell 名是一类，见下一条）。
    hook = make_allowed_tools_hook(frozenset({"read_file"}))
    result = _call(hook, "bash", "bash")
    assert result[0] == "reject" and "bash" in result[1]


# ── shell 名展开：作者写 execute_cmd，归一名 mcp_exec_command 在清单内 ──


def test_whitelist_expands_shell_names():
    hook = make_allowed_tools_hook(frozenset({"execute_cmd"}))
    # 白名单对五个 shell 名同样展开（详设 §4.3.5）：写了任一个，五个都视为在清单内。
    assert _call(hook, "execute_cmd", "execute_cmd") is None
    assert _call(hook, "exec_command", "mcp_exec_command") is None
    assert _call(hook, "bash", "bash") is None
    assert _call(hook, "create_terminal", "create_terminal") is None
    # 非 shell 工具不因此进清单。
    assert _call(hook, "read_file", "read_file")[0] == "reject"


def test_a_whitelisted_author_name_is_accepted_by_its_own_raw_name():
    """作者写 `execute_cmd`、调用原名也是 `execute_cmd` → 放行（并集语义的单测钉格）。

    2026-10-22 的真实循环里这一格是红的：展开把作者名**替换**成引擎名，集合里没有原名，
    作者写在清单里那名工具被自己的白名单拒掉、一次都没跑（§4.3.5 末句要的是并集）。
    """
    hook = make_allowed_tools_hook(frozenset({"execute_cmd"}))
    assert _call(hook, "execute_cmd", "execute_cmd") is None, (
        "清单内的作者名被自己配的白名单拒掉了"
    )


def test_a_whitelisted_engine_name_accepts_the_engine_name_too():
    """对照格：作者直接写引擎名 `mcp_exec_command`，归一名命中 → 放行。"""
    hook = make_allowed_tools_hook(frozenset({"mcp_exec_command"}))
    assert _call(hook, "mcp_exec_command", "mcp_exec_command") is None
    # 引擎名同样展开（五名同族），`exec_command` 归一后是它 → 放行。
    assert _call(hook, "exec_command", "mcp_exec_command") is None


#: 框架到钩子时真实给的（原名, 归一名）对：别名表只归一 `exec_command`，不认 `execute_cmd`。
_FRAMEWORK_SHELL_PAIRS = (
    ("bash", "bash"),
    ("exec_command", "mcp_exec_command"),
    ("execute_cmd", "execute_cmd"),
    ("mcp_exec_command", "mcp_exec_command"),
    ("create_terminal", "create_terminal"),
)


@pytest.mark.parametrize("listed", [original for original, _ in _FRAMEWORK_SHELL_PAIRS])
def test_any_one_shell_name_in_the_list_admits_all_five(listed):
    """清单写五个 shell 名中任一个，五个都放行；入参对取框架真实形态（!881 检视 D8 披露的语义）。

    修前清单写 `execute_cmd` 以外的任一个时，`("execute_cmd", "execute_cmd")` 被拒：框架不把它归为
    shell 名，钩子只看原名与框架归一名。期望值来源：详设 §4.3.5「白名单对这五个名字同样展开」。
    去掉钩子里 runtime 侧 shell 归一那一步即转红。
    """
    hook = make_allowed_tools_hook(frozenset({listed}))
    denied = [pair for pair in _FRAMEWORK_SHELL_PAIRS if _call(hook, *pair) is not None]
    assert not denied, f"清单 [{listed}] 拒掉了同族 shell 工具：{denied}"
    assert _call(hook, "read_file", "read_file")[0] == "reject", "非 shell 工具不因此进清单"


def test_a_name_that_is_in_neither_form_is_still_rejected_with_the_raw_name():
    """并集不放大：两种写法都不在清单里的工具照旧被拒，文本用调用原名。"""
    hook = make_allowed_tools_hook(frozenset({"execute_cmd"}))
    result = _call(hook, "mcp_free_search", "mcp_free_search")
    assert result is not None and result[0] == "reject"
    assert "mcp_free_search" in result[1]


def test_reject_when_name_empty_falls_back_to_normalized():
    hook = make_allowed_tools_hook(frozenset({"bash"}))
    # 原名为空时，用归一名显示在拒绝文本里。
    result = _call(hook, "", "read_file")
    assert result[0] == "reject" and "read_file" in result[1]


#: 框架别名表里**非 shell** 的条目（`TOOL_NAME_ALIASES` 快照），入参对取框架真实形态：
#: `resolve_interrupt` 用该表填 `normalized_tool_name`，所以原名 `free_search` 到钩子时
#: 归一名就是 `mcp_free_search`，不是它自己。
_FRAMEWORK_NON_SHELL_PAIRS = (
    ("free_search", "mcp_free_search"),
    ("paid_search", "mcp_paid_search"),
    ("fetch_webpage", "mcp_fetch_webpage"),
    ("web_fetch_webpage", "mcp_fetch_webpage"),
)


@pytest.mark.parametrize("original,normalized", _FRAMEWORK_NON_SHELL_PAIRS)
def test_a_non_shell_alias_is_not_admitted_by_its_normalized_name(original, normalized):
    """非 shell 别名不得靠框架归一名进清单（#498）：归一名比对仅对 shell 族成立。

    入参必须是框架真实形态 `(原名, 归一名)`（同 `_FRAMEWORK_SHELL_PAIRS` 的约定）。只给
    runtime 侧 `normalize_shell_tool_name` 那一路限域、留框架归一名对全族生效时，本条在
    `normalized in expanded` 处直接 `return None`，断言转红——这正是 #498 的绕行口。
    """
    hook = make_allowed_tools_hook(frozenset({normalized}))
    result = _call(hook, original, normalized)
    assert result is not None, (
        f"清单只写归一名 {normalized}，原名 {original} 不应被放行"
    )
    assert result[0] == "reject" and original in result[1]


def test_a_non_shell_engine_name_still_matches_itself():
    """收紧只针对「族内串味」：清单写归一名、调用也用归一名，照旧放行。"""
    hook = make_allowed_tools_hook(frozenset({"mcp_free_search"}))
    assert _call(hook, "mcp_free_search", "mcp_free_search") is None


def test_the_shell_alias_step_still_expands_execute_cmd():
    """限域之后 shell 族仍走归一名：清单写 bash，`execute_cmd` 照旧在清单内。"""
    hook = make_allowed_tools_hook(frozenset({"bash"}))
    assert _call(hook, "execute_cmd", "execute_cmd") is None
