# coding: utf-8

"""护栏启动警告（Feat-DFX-003b §9.1 / §4.4.2，判据 T30）。

**期望值只从详设取**（§9.1 第 1329–1330 行）：四条警告均为 WARNING 级、记录器名
`agent_runtime.bootstrap.guardrail_wiring`、消息以「护栏启动警告：」开头，其后是固定短语
`内置规则条数为零`、`解析后端缺失`、`deny 规则含通配符`（另点名规则标识）、
`并行工具调用开关为真`；未启用时 INFO 一行含「护栏未启用」；启用时一条装配摘要，
含七项（工具级条数、规则条数、白名单条数、文件护栏条数、内置规则条数、解析后端可用、
框架是否有路径防护）。

**判定面照详设 §4.3.2 第 713 行、H5 与 T30 行**：`*` 与 `?` 都是 agent-core 的受限字符类，
故两者都告警；`re:` 前缀走正则、不经受限字符类（前缀识别 = 去首尾空白后不分大小写，
与框架 shell 规则匹配的公开入口 `tiered_policy.tiered_policy_rule_matches` 一致），故 `re:.*` 与 ` RE:a*` 都不告警；
含 `[` 而无 `*`/`?` 的模式由 `match_wildcard` 按字面转义，也不告警。

**这组判据必须能红**：删任一条警告分支、改前缀字面、把记录器换成 `__name__`、
把并行警告挪到幂等返回那一支，都会让某条判据转红。
"""
from __future__ import annotations

import inspect
import logging
import re

import pytest

from agent_runtime.adapters.outbound.agentcore.guardrail import startup_warnings
from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (
    GuardrailInstaller,
)
from agent_runtime.bootstrap.config import guardrail_wiring
from agent_runtime.bootstrap.config.runtime_config import (
    GuardrailConfig,
    GuardrailFileEntry,
    GuardrailRule,
)
from agent_runtime.tests.doubles import RecordingAuditSink
from agent_runtime.tests.test_guardrail_wiring import _FakeConfig

PINNED_LOGGER = "agent_runtime.bootstrap.guardrail_wiring"
PREFIX = "护栏启动警告："


# ── 夹具 ────────────────────────────────────────────────────────────────────


def _perms(*, rules=None, tools=None, allowed_tools=(), file_guard=None, shell_tools=None):
    """真 `GuardrailConfig`（护栏段本身）；`shell_tools` 参数保留只为调用点不必改，不再被读。"""
    del shell_tools  # `GuardrailConfig` 没有这个字段（rail 的 tool_names 取父类缺省）
    return GuardrailConfig(
        enabled=True,
        rules=rules if rules is not None else {},
        tools=tools or {},
        allowed_tools=tuple(allowed_tools),
        file_guard=file_guard or {},
        # F7：`file-guard` 非空必须有工作区根（真数据类会校验），本文件的判据不考察该字段。
        workspace_root="/tmp/ws" if file_guard else "",
    )


def _wiring(perms, *, sink=None):
    """`perms` 就是真 `GuardrailConfig`（护栏段），不再是宿主侧另一个对象的段名。"""
    config = _FakeConfig(
        enabled=True,
        rules=dict(perms.rules),
        tools=dict(perms.tools),
        allowed_tools=tuple(perms.allowed_tools),
        file_guard=dict(perms.file_guard),
        workspace_root=perms.workspace_root,
    )
    return guardrail_wiring.build_guardrail_wiring(config, audit_sink=sink)


def _warnings(caplog) -> list[logging.LogRecord]:  # noqa: ANN001
    return [r for r in caplog.records if r.levelno == logging.WARNING]


def _messages(records) -> list[str]:  # noqa: ANN001
    return [r.getMessage() for r in records]


def _quiet_probes(monkeypatch, *, builtin=5, parse_ok=True):
    """把两条框架探测桩掉，让判据只看被考察的那一条（其余保持「正常」）。"""
    monkeypatch.setattr(startup_warnings, "builtin_rule_count", lambda: builtin)
    monkeypatch.setattr(startup_warnings, "parse_backend_available", lambda: parse_ok)


# ── 四条警告 ────────────────────────────────────────────────────────────────


def test_builtin_rules_absent_is_warned_with_the_pinned_literal(monkeypatch, caplog) -> None:
    """内置规则条数为零 → WARNING，前缀 + 固定短语，记录器名是设计字面。"""
    _quiet_probes(monkeypatch, builtin=0)
    caplog.set_level(logging.INFO)

    _wiring(_perms(), sink=RecordingAuditSink())

    hits = [r for r in _warnings(caplog) if "内置规则条数为零" in r.getMessage()]
    assert hits, f"没有记内置规则为零的警告：{_messages(_warnings(caplog))}"
    assert hits[0].getMessage().startswith(PREFIX), hits[0].getMessage()
    assert hits[0].name == PINNED_LOGGER, (
        f"记录器名是 {hits[0].name}，详设 §9.1 钉的是 {PINNED_LOGGER}"
    )


def test_parse_backend_absent_is_warned(monkeypatch, caplog) -> None:
    """解析后端缺失 → WARNING（桩化探测为不可用）。"""
    _quiet_probes(monkeypatch, parse_ok=False)
    caplog.set_level(logging.INFO)

    _wiring(_perms(), sink=RecordingAuditSink())

    hits = [r for r in _warnings(caplog) if "解析后端缺失" in r.getMessage()]
    assert hits, f"没有记解析后端缺失：{_messages(_warnings(caplog))}"
    assert hits[0].getMessage().startswith(PREFIX)
    assert hits[0].name == PINNED_LOGGER


def test_deny_rule_with_wildcard_is_warned_and_names_the_rule(monkeypatch, caplog) -> None:
    """`deny` 规则含 `*` → 每条一次 WARNING，另点名规则标识。"""
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)
    rules = {
        "no_rm": GuardrailRule(pattern="rm *", action="deny", tools=("execute_cmd",)),
        "no_shutdown": GuardrailRule(pattern="*shutdown*", action="deny", tools=("execute_cmd",)),
        "allow_ls": GuardrailRule(pattern="ls *", action="allow", tools=("execute_cmd",)),
    }

    _wiring(_perms(rules=rules), sink=RecordingAuditSink())

    hits = [r for r in _warnings(caplog) if "deny 规则含通配符" in r.getMessage()]
    assert len(hits) == 2, f"两条 deny 通配符规则应各记一次，实际 {_messages(hits)}"
    text = " ".join(_messages(hits))
    assert "no_rm" in text and "no_shutdown" in text, text
    assert "allow_ls" not in text, f"allow 规则被误报：{text}"
    assert all(r.name == PINNED_LOGGER for r in hits)


def test_a_regex_deny_rule_is_not_reported_as_wildcard(monkeypatch, caplog) -> None:
    """`re:` 前缀走正则、不经受限字符类，故不告警（详设 §4.3.2 第 713 行、H5）。

    `re:.*` 是作者显式写的最宽拒绝，不是静默漏判——告警它的意义与告警 `*` 相反。
    """
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)
    rules = {
        "regex_deny": GuardrailRule(pattern="re:.*sudo.*", action="deny", tools=("execute_cmd",)),
    }

    _wiring(_perms(rules=rules), sink=RecordingAuditSink())

    assert not [r for r in _warnings(caplog) if "deny 规则含通配符" in r.getMessage()], (
        f"`re:` 正则被当成通配符：{_messages(_warnings(caplog))}"
    )


def test_a_question_mark_deny_rule_is_warned(monkeypatch, caplog) -> None:
    """`?` 同样是受限字符类（恰好一个字符），`deny` 规则含它就告警（§4.3.2 第 713 行）。

    失效机理与 `*` 相同：`rm ?` 不匹配多字符参数，规则不命中就落到默认动作。
    固定短语不变（§9.1 第 1330 行四短语未扩），仍是「前缀 + `deny 规则含通配符` + 标识」。
    """
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)
    rules = {
        "no_rm_q": GuardrailRule(pattern="rm -r?", action="deny", tools=("execute_cmd",)),
    }

    _wiring(_perms(rules=rules), sink=RecordingAuditSink())

    hits = [r for r in _warnings(caplog) if "deny 规则含通配符" in r.getMessage()]
    assert len(hits) == 1, f"含 `?` 的 deny 规则应告警一次，实际 {_messages(hits)}"
    assert "no_rm_q" in hits[0].getMessage(), hits[0].getMessage()
    assert hits[0].getMessage().startswith(PREFIX)


def test_a_regex_deny_rule_with_a_leading_space_and_upper_case_is_not_warned(
    monkeypatch, caplog
) -> None:
    """` RE:a*` 不告警（一格覆盖两种退化：区分大小写、不去首尾空白）。

    agent-core 的识别是 `pattern.strip()` 后 `p.lower().startswith("re:")`，所以前导空白
    与大写都仍算 `re:`。本仓若把判定写成 `pattern.startswith("re:")`，这一格即转红。
    """
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)
    rules = {
        "regex_upper": GuardrailRule(pattern=" RE:a*", action="deny", tools=("execute_cmd",)),
    }

    _wiring(_perms(rules=rules), sink=RecordingAuditSink())

    assert not [r for r in _warnings(caplog) if "deny 规则含通配符" in r.getMessage()], (
        f"`re:` 的合法写法被误报成通配符：{_messages(_warnings(caplog))}"
    )


def test_a_bracket_pattern_without_star_or_question_is_not_warned(monkeypatch, caplog) -> None:
    """含 `[` 而无 `*`、`?` 的模式不告警——`match_wildcard` 把 `[` 按字面转义。"""
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)
    rules = {
        "bracket": GuardrailRule(pattern="rm -f file[0-9].log", action="deny", tools=("execute_cmd",)),
    }

    _wiring(_perms(rules=rules), sink=RecordingAuditSink())

    assert not [r for r in _warnings(caplog) if "deny 规则含通配符" in r.getMessage()], (
        f"含方括号的模式被误报：{_messages(_warnings(caplog))}"
    )


def test_the_framework_wildcard_and_regex_recognition_are_pinned() -> None:
    """钉格：两条框架事实（`?` 是受限字符类、`re:` 识别去空白且不分大小写）。

    本仓的告警判定面直接建在这两条上：框架改了任一条的语义，告警就会静默漂移成
    多报或漏报，而判据只看我方行为是发现不了的，故直接钉框架。`?` 那条钉公开函数
    `match_wildcard` 的源码形状；`re:` 那条经框架**公开**的单条规则匹配入口
    `tiered_policy_rule_matches` 按行为判（shell 类规则即走框架的 `re:` 识别）：
    同一个正则体，带空白、大写前缀时仍按正则命中，去掉前缀则按字面相等、不命中。
    """
    from openjiuwen.harness.security import patterns, tiered_policy

    wildcard_src = inspect.getsource(patterns.match_wildcard)
    assert 'escaped.replace("?", ' in wildcard_src, (
        "框架 match_wildcard 不再把 `?` 当受限字符类，本仓的告警判定面需重审"
    )
    assert "|[]" in wildcard_src or "[]\\" in wildcard_src, (
        "框架 match_wildcard 的转义集合里看不到 `[`，`[` 格的结论需重审"
    )

    def _shell_rule_matches(pattern: str) -> bool:
        # `bash` 属框架的 shell 类工具，单条规则匹配由它走 `re:` 识别 + 正则 / 通配 / 字面三支。
        return tiered_policy.tiered_policy_rule_matches(
            "bash", pattern, {"command": "rm -rf /tmp/x"}, ["bash"]
        )

    assert _shell_rule_matches("^rm") is False, (
        "对照格失效：无前缀的 `^rm` 本应按字面相等判、不命中，下面两格分辨不出 `re:` 识别"
    )
    assert _shell_rule_matches(" re:^rm") is True, (
        "框架 `re:` 识别不再去首尾空白，本仓的 ` RE:a*` 格结论需重审"
    )
    assert _shell_rule_matches("RE:^rm") is True, (
        "框架 `re:` 识别不再不分大小写，本仓的 ` RE:a*` 格结论需重审"
    )


def test_no_warning_when_all_four_conditions_are_absent(monkeypatch, caplog) -> None:
    """对照格：四条都不满足时，一条启动警告都不许有。"""
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)
    rules = {"no_rm": GuardrailRule(pattern="rm -rf", action="deny", tools=("execute_cmd",))}

    _wiring(_perms(rules=rules), sink=RecordingAuditSink())

    assert [r for r in _warnings(caplog) if PREFIX in r.getMessage()] == [], (
        f"条件都不满足却告警：{_messages(_warnings(caplog))}"
    )


# ── 装配摘要与未启用 ────────────────────────────────────────────────────────


def test_the_assembly_summary_carries_the_seven_items(monkeypatch, caplog) -> None:
    """§9.1：装配摘要含七项。"""
    _quiet_probes(monkeypatch)
    caplog.set_level(logging.INFO)

    _wiring(
        _perms(
            rules={"r": GuardrailRule(pattern="rm -rf", action="deny", tools=("execute_cmd",))},
            tools={"execute_cmd": "ask"},
            allowed_tools=("read_file",),
            file_guard={"w": GuardrailFileEntry(path="/tmp/w", read="allow", write="ask")},
        ),
        sink=RecordingAuditSink(),
    )

    summaries = [r.getMessage() for r in caplog.records if "护栏装配摘要" in r.getMessage()]
    assert summaries, "没有装配摘要"
    for item in ("工具级条数", "规则条数", "白名单条数", "文件护栏条数", "内置规则条数",
                 "解析后端可用", "框架有路径防护"):
        assert item in summaries[0], f"装配摘要缺「{item}」：{summaries[0]}"


def _is_disabled_info(record: logging.LogRecord) -> bool:
    return record.levelno == logging.INFO and "护栏未启用" in record.getMessage()


def test_disabled_guardrail_logs_the_info_line(caplog) -> None:
    """未启用 → INFO 一行含「护栏未启用」（部署检查据此确认开关）。"""
    caplog.set_level(logging.INFO)

    guardrail_wiring.build_guardrail_wiring(_FakeConfig(enabled=False))

    infos = [r for r in caplog.records if _is_disabled_info(r)]
    assert infos, f"没有「护栏未启用」信息日志：{[r.getMessage() for r in caplog.records]}"
    assert infos[0].name == PINNED_LOGGER


# ── 并行工具调用开关（§4.4.2，落点在安装器）────────────────────────────────


class _Rail:
    priority = 200


class _Agent:
    def __init__(self, *, deep=None, react=None, fail_register: bool = False) -> None:
        self._registered: list = []
        self._deep = deep
        self._config = react
        self.fail_register = fail_register
        self.register_calls = 0

    @property
    def deep_config(self):
        return self._deep

    async def register_rail(self, rail) -> None:  # noqa: ANN001
        if self.fail_register:
            raise RuntimeError("注册失败")
        self.register_calls += 1
        self._registered.append(rail)


class _DeepConfig:
    def __init__(self, flag: bool) -> None:
        self.parallel_tool_calls = flag


class _ReactConfig:
    def __init__(self, flag: bool) -> None:
        self.parallel_tool_calls = flag


def _install(monkeypatch, agent):
    import asyncio

    monkeypatch.setattr(
        "agent_runtime.adapters.outbound.agentcore.guardrail.installer"
        "._is_deepagent_with_permissions",
        lambda _a: False,
    )
    monkeypatch.setattr(
        "agent_runtime.adapters.outbound.agentcore.guardrail.installer"
        "._has_conflicting_rail",
        lambda _a, _p: False,
    )
    installer = GuardrailInstaller(_Rail())
    return asyncio.run(installer.install(agent)), installer


@pytest.mark.parametrize(
    ("agent_kwargs", "expect_warning"),
    [
        ({"deep": _DeepConfig(True)}, True),
        ({"deep": _DeepConfig(False)}, False),
        ({"react": _ReactConfig(True)}, True),
        ({"react": _ReactConfig(False)}, False),
        ({}, False),
    ],
)
def test_parallel_tool_calls_switch_warns_when_true(
    monkeypatch, caplog, agent_kwargs, expect_warning
) -> None:
    """能读到并行开关且为真 → 一条 WARNING；为假或读不到 → 不记（§4.4.2）。"""
    caplog.set_level(logging.INFO)

    _install(monkeypatch, _Agent(**agent_kwargs))

    hits = [r for r in _warnings(caplog) if "并行工具调用开关为真" in r.getMessage()]
    assert bool(hits) is expect_warning, (
        f"并行开关读数与告警不符（{agent_kwargs}）：{_messages(_warnings(caplog))}"
    )
    if hits:
        assert hits[0].getMessage().startswith(PREFIX)
        assert hits[0].name == PINNED_LOGGER
        assert "H2" in hits[0].getMessage() or "§4.10" in hits[0].getMessage(), (
            "§4.4.2 要求这条警告指向 H2（§4.10）"
        )


def test_the_parallel_warning_is_not_repeated_on_idempotent_install(
    monkeypatch, caplog
) -> None:
    """同实例第二次 install 幂等返回，不重复发警告（日志不被重复请求刷满）。"""
    import asyncio

    caplog.set_level(logging.INFO)
    agent = _Agent(deep=_DeepConfig(True))
    installed, installer = _install(monkeypatch, agent)
    assert installed is True

    again = asyncio.run(installer.install(agent))

    assert again is False, "同实例第二次安装应幂等返回 False"
    hits = [r for r in _warnings(caplog) if "并行工具调用开关为真" in r.getMessage()]
    assert len(hits) == 1, f"并行警告重发了：{_messages(hits)}"


# ── 钉格：框架私有读法 ──────────────────────────────────────────────────────


def test_the_react_agent_private_config_read_is_pinned() -> None:
    """`ReActAgent` 的并行开关只挂在私有 `_config` 上——框架改属性名即转红。

    本判据不实例化真智能体（那要模型与存储），只钉住两件事：框架的 `ReActAgent`
    `__init__` 里确实写 `self._config =`，且 `ReActAgentConfig` 上有
    `parallel_tool_calls` 字段且缺省为真。
    """
    from openjiuwen.core.single_agent.agents.react_agent import (
        ReActAgent,
        ReActAgentConfig,
    )

    source = inspect.getsource(ReActAgent.__init__)
    assert re.search(r"self\._config\s*=", source), (
        "框架 ReActAgent.__init__ 不再写 self._config =，本模块的私有读法已失效"
    )
    field = ReActAgentConfig.model_fields.get("parallel_tool_calls")
    assert field is not None, "ReActAgentConfig 不再有 parallel_tool_calls 字段"
    assert field.default is True, f"框架把并行缺省改成 {field.default}，需重审该警告"
