# coding: utf-8

"""护栏配置数据类的启动期校验判据（Feat-DFX-003b §4.3.2 的 F1–F9）。

## 判什么

`GuardrailConfig`／`GuardrailRule`／`GuardrailFileEntry` 三个数据类是**严格段**
（类级无注解属性 `strict_section = True`），`__post_init__` 在配置读取时拒收
F1–F9 各对应 agent-core 里一个「静默变宽松」的入口（实测 `rm -rf` 一类命令在这些
配置下得到放行）与一处作者笔误。本组钉住每个失败条件的触发与合法值放行。

## 期望值来源

详设 §4.3.2 的 F1–F9 失败清单（失败条件 + 不拦会怎样）；F6 的「框架是否有路径
防护」由导入探测判（§4.3.3，不读版本号），0.1.17.post1 上有 `file_guard` 模块。
动作取值词表 `{allow, ask, deny}` 出自详设 §4.3.2 F2 与 §4.3.4 转换映射。
"""

from __future__ import annotations

import dataclasses
from pathlib import Path

import pytest

from agent_runtime.bootstrap.config.loader import (
    STRICT_SECTION_ATTR,
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import (
    GuardrailConfig,
    GuardrailFileEntry,
    GuardrailRule,
    RuntimeConfig,
    _framework_has_path_guard,
)
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.ports.guardrail import SHELL_TOOL_NAMES


def _load_guardrail(yaml_text: str, tmp_path: Path) -> RuntimeConfig:
    """T92 装载集成：真实 loader + 文件 source + 唯一 env_prefix（避免环境变量干扰）。"""
    path = tmp_path / "runtime.yaml"
    path.write_text(yaml_text, encoding="utf-8")
    loader = ConfigLoader(env_prefix="TEST_DFX003_GX_")
    return loader.load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))


# ── 严格段标记是类级属性（非字段）─────────────────────────────


def test_guardrail_classes_are_strict_sections():
    for cls in (GuardrailConfig, GuardrailRule, GuardrailFileEntry):
        assert "strict_section" not in {f.name for f in dataclasses.fields(cls)}
        assert getattr(cls, STRICT_SECTION_ATTR, False) is True


def test_runtime_config_guardrail_defaults_to_none():
    # 整段缺省即未启用（与 concurrency 同一形态：Optional + None 缺省）。
    assert RuntimeConfig().guardrail is None


# ── F2：动作取值词表 ──────────────────────────────────────────


def test_f2_defaults_illegal_value_raises():
    with pytest.raises(ValueError, match="defaults 取值非法"):
        GuardrailConfig(defaults="maybe")


def test_f2_defaults_legal_or_empty_ok():
    assert GuardrailConfig(defaults="allow").defaults == "allow"
    assert GuardrailConfig().defaults == ""  # 留空＝回落兜底请求确认


def test_f2_tool_action_illegal_value_raises():
    with pytest.raises(ValueError, match="tools.bash 取值非法"):
        GuardrailConfig(tools={"bash": "maybe"})


def test_f2_file_guard_axis_illegal_value_raises():
    with pytest.raises(ValueError, match="read 取值非法"):
        GuardrailFileEntry(path="/etc", read="maybe")


def test_f2_rule_action_illegal_value_raises():
    with pytest.raises(ValueError, match="action 取值非法"):
        GuardrailRule(pattern="rm", action="maybe", tools=("bash",))


# ── F3：规则三要素缺失 ────────────────────────────────────────


def test_f3_rule_missing_pattern_raises():
    with pytest.raises(ValueError, match="缺 pattern"):
        GuardrailRule(pattern="", action="deny", tools=("bash",))


def test_f3_rule_missing_action_raises():
    with pytest.raises(ValueError, match="缺 action"):
        GuardrailRule(pattern="rm", action="", tools=("bash",))


def test_f3_rule_missing_tools_raises():
    with pytest.raises(ValueError, match="缺 tools"):
        GuardrailRule(pattern="rm", action="deny", tools=())


# ── F4：规则工具须全为 shell 类 ───────────────────────────────


def test_f4_rule_with_non_shell_tool_raises():
    # read_file 不在作者面 5 名 shell 集合里 → 整条规则会被静默跳过。
    with pytest.raises(ValueError, match="非 shell 类"):
        GuardrailRule(pattern="rm", action="deny", tools=("read_file",))


def test_f4_rule_with_all_shell_names_ok():
    # 5 名 shell 工具任一组合都合法（归一在引擎入口与转换器，此处只查类别）。
    rule = GuardrailRule(
        pattern="rm", action="deny", tools=tuple(SHELL_TOOL_NAMES)
    )
    assert set(rule.tools) == set(SHELL_TOOL_NAMES)


# ── F5：re: 前缀正则可编译 ────────────────────────────────────


def test_f5_re_pattern_bad_raises():
    with pytest.raises(ValueError, match="re: 正则"):
        GuardrailRule(pattern="re:[unclosed", action="deny", tools=("bash",))


def test_f5_re_pattern_good_ok():
    assert GuardrailRule(pattern="re:^rm ", action="deny", tools=("bash",)).pattern == "re:^rm "
    # 非 re: 前缀不编译。
    assert GuardrailRule(pattern="rm *", action="deny", tools=("bash",)).pattern == "rm *"


def test_f5_upper_case_re_prefix_bad_regex_raises():
    """`RE:` 大写前缀的坏正则也启动失败（F5 的识别不分大小写，对齐 agent-core）。

    裸 `startswith("re:")` 会跳过这一格：我方不编译校验，而 agent-core 的
    `_shell_pattern_matches` 仍按正则处理，坏正则到求值期才现形。
    """
    with pytest.raises(ValueError, match="re: 正则"):
        GuardrailRule(pattern="RE:[unclosed", action="deny", tools=("bash",))


def test_f5_leading_space_re_prefix_bad_regex_raises():
    """带前导空白的 ` re:` 坏正则同样启动失败（F5 的识别去首尾空白）。"""
    with pytest.raises(ValueError, match="re: 正则"):
        GuardrailRule(pattern="  re:[unclosed", action="deny", tools=("bash",))


def test_f5_upper_case_and_spaced_re_prefix_good_regex_ok():
    """对照格：大写与空白两种写法下的**合法**正则不被误拒。"""
    assert GuardrailRule(pattern="RE:^rm ", action="deny", tools=("bash",)).pattern == "RE:^rm "
    assert GuardrailRule(pattern=" re:^rm ", action="deny", tools=("bash",)).pattern == " re:^rm "


# ── F6：file-guard 非空须框架有路径防护（导入探测）─────────────


def test_f6_probe_true_on_current_framework():
    # 0.1.17.post1 有 openjiuwen.harness.security.file_guard → 探测通过。
    assert _framework_has_path_guard() is True


def test_f6_file_guard_without_workspace_root_is_f7_not_f6():
    # F6 与 F7 同以 file_guard 非空为前提：本测试只证 F7 先于 F6 触发（未配根）。
    with pytest.raises(ValueError, match="workspace-root"):
        GuardrailConfig(file_guard={"a": GuardrailFileEntry(path="/etc")})


# ── F7：file-guard 非空须配 workspace-root ────────────────────


def test_f7_file_guard_without_workspace_root_raises():
    with pytest.raises(ValueError, match="workspace-root"):
        GuardrailConfig(
            file_guard={"a": GuardrailFileEntry(path="/etc")},
            workspace_root="",
        )


def test_f7_file_guard_with_workspace_root_ok():
    cfg = GuardrailConfig(
        file_guard={"a": GuardrailFileEntry(path="/etc", read="deny")},
        workspace_root="/workspace",
    )
    assert cfg.workspace_root == "/workspace"


# ── F8：文件护栏条目 path 写法 ────────────────────────────────


def test_f8_path_missing_raises():
    with pytest.raises(ValueError, match="缺 path"):
        GuardrailFileEntry(path="")


def test_f8_path_relative_raises():
    with pytest.raises(ValueError, match="不是绝对路径"):
        GuardrailFileEntry(path="secrets/key.pem")


def test_f8_path_only_root_raises():
    for p in ("/", "//"):
        with pytest.raises(ValueError, match="只有根"):
            GuardrailFileEntry(path=p)


def test_f8_path_expansion_raises():
    for p in ("~/.ssh", "$HOME/.ssh"):
        with pytest.raises(ValueError, match="写法非法"):
            GuardrailFileEntry(path=p)


def test_f8_path_wildcards_raise():
    for p in (".", "..", "*", "**"):
        with pytest.raises(ValueError, match="写法非法"):
            GuardrailFileEntry(path=p)


def test_f8_path_absolute_ok():
    assert GuardrailFileEntry(path="/etc/ssl", read="deny").path == "/etc/ssl"


# ── F9：allowed-tools 含空串 ──────────────────────────────────


def test_f9_allowed_tools_empty_string_raises():
    with pytest.raises(ValueError, match="空串"):
        GuardrailConfig(allowed_tools=("", "bash"))


def test_f9_allowed_tools_normal_ok():
    assert GuardrailConfig(allowed_tools=("bash", "execute_cmd")).allowed_tools == (
        "bash",
        "execute_cmd",
    )
    # 空清单＝不设限（合法，不是笔误）。
    assert GuardrailConfig(allowed_tools=()).allowed_tools == ()


# ── T92：装载集成（真实 loader，未知键 + 非法动作均启动失败、含 guardrail 路径）──


def test_t92_unknown_key_in_guardrail_section_fails_at_load(tmp_path):
    # 严格段未知键 → loader 的 _reject_unknown_keys 抛 ConfigError，消息含完整键路径。
    yaml = "guardrail:\n  enabled: true\n  bogus-key: value\n"
    with pytest.raises(ConfigError, match="guardrail"):
        _load_guardrail(yaml, tmp_path)


def test_t92_illegal_action_in_guardrail_section_fails_at_load(tmp_path):
    # 非法动作值 → 数据类 __post_init__ 的 ValueError 被 loader _bind 包成 ConfigError，
    # 消息含 guardrail 路径前缀（钉住异常类型：ConfigError，不是裸 ValueError 逃出）。
    yaml = "guardrail:\n  enabled: true\n  defaults: maybe\n"
    with pytest.raises(ConfigError, match="guardrail"):
        _load_guardrail(yaml, tmp_path)


def test_t92_legal_guardrail_section_loads(tmp_path):
    yaml = (
        "guardrail:\n"
        "  enabled: true\n"
        "  defaults: deny\n"
        "  workspace-root: /workspace\n"
        "  file-guard:\n"
        "    secrets:\n"
        "      path: /etc/ssl\n"
        "      read: deny\n"
        "      write: deny\n"
    )
    cfg = _load_guardrail(yaml, tmp_path)
    assert cfg.guardrail is not None
    assert cfg.guardrail.enabled is True
    assert cfg.guardrail.defaults == "deny"
    assert cfg.guardrail.workspace_root == "/workspace"
    assert cfg.guardrail.file_guard["secrets"].path == "/etc/ssl"
