# coding: utf-8

"""会话请求头转发策略（Feat-Func-043b §4.7，详设条目 DS-f315dd4ab9a2 的过滤侧）。

## 它防的是什么

- 入站请求头整包透传到远端（含 ``Authorization``、``Cookie``）——凭据经会话数据片段
  进入南向报文，比上游核心仓弱（详设 §4.7 现状段）。
- 未知模式名静默按全量或按缺省放行——配置拼错就变成静默的全量透传。
- 兼容补丁登记的同名模式被重复登记覆盖——存量行为被后来的补丁悄悄改掉。

## 期望值来源

详设 ``Feat-Func-043b`` §4.7 模式表（6 个敏感头按小写比较、``none`` 空映射、
``legacy-full`` 由兼容补丁登记、其余名字 E17（本体异常为适配层自持的
``SessionHeaderModeConfigError``，装配层翻译为 ``ConfigError``）、同名重复登记
``ValueError``）；排除名单与上游核心仓 ``/v1/query`` 头表相同（详设判断 9）。
"""

from __future__ import annotations

import ast
import re
from pathlib import Path
from typing import Mapping

import pytest

from agent_runtime.adapters.outbound.remote.session_headers import (
    SessionHeaderMode,
    SessionHeaderModeConfigError,
    filter_session_headers,
    register_session_header_mode,
)

#: 详设 §4.7 的 6 个敏感头（按小写比较）。
SENSITIVE = (
    "authorization",
    "cookie",
    "set-cookie",
    "x-api-key",
    "proxy-authorization",
    "x-csrf-token",
)


def _mixed_case_headers() -> dict:
    """6 个敏感头各以不同大小写拼法出现，加 3 个普通头。"""
    return {
        "Authorization": "Bearer in-01",
        "COOKIE": "sid=abc",
        "Set-Cookie": "refresh=r1",
        "X-Api-Key": "key-1",
        "proxy-Authorization": "Basic pp",
        "x-CSRF-Token": "csrf-1",
        "X-Trace-Id": "trace-1",
        "Content-Type": "application/json",
        "Accept-Language": "zh-CN",
    }


def test_sensitive_excluded_drops_only_the_six_by_lowercase_comparison() -> None:
    """缺省模式：6 个敏感头按小写比较剔除，其余原样保留（含值）。"""
    result = filter_session_headers(_mixed_case_headers(), "sensitive-excluded")
    for name in SENSITIVE:
        assert name not in {k.lower() for k in result}, f"敏感头 {name} 未被剔除"
    assert result["X-Trace-Id"] == "trace-1"
    assert result["Content-Type"] == "application/json"
    assert result["Accept-Language"] == "zh-CN"
    assert len(result) == 3


def test_sensitive_excluded_accepts_the_enum_value() -> None:
    result = filter_session_headers(_mixed_case_headers(), SessionHeaderMode.SENSITIVE_EXCLUDED)
    assert len(result) == 3
    assert "authorization" not in {k.lower() for k in result}


def test_none_mode_yields_empty_mapping() -> None:
    assert filter_session_headers(_mixed_case_headers(), "none") == {}
    assert filter_session_headers(_mixed_case_headers(), SessionHeaderMode.NONE) == {}
    assert filter_session_headers({}, "none") == {}


def test_registered_mode_is_invoked_with_the_full_mapping() -> None:
    """legacy-full 的登记形态：全量透传函数收到完整映射。"""
    seen: list[Mapping[str, str]] = []

    def full_passthrough(headers: Mapping[str, str]) -> dict[str, str]:
        seen.append(headers)
        return dict(headers)

    register_session_header_mode("legacy-full-passthrough", full_passthrough)
    headers = _mixed_case_headers()
    result = filter_session_headers(headers, "legacy-full-passthrough")
    assert result == headers
    assert seen[0] is headers or dict(seen[0]) == headers


def test_registered_custom_mode_may_transform() -> None:
    register_session_header_mode("keep-trace-only", lambda h: {
        k: v for k, v in h.items() if k.lower().startswith("x-trace")
    })
    result = filter_session_headers(_mixed_case_headers(), "keep-trace-only")
    assert result == {"X-Trace-Id": "trace-1"}


@pytest.mark.parametrize("name", ["full", "Sensitive-Excluded", "", "  "], ids=[
    "typo", "wrong-case-of-built-in", "empty", "blank",
])
def test_unknown_mode_name_raises_the_mode_config_error_e17(name: str) -> None:
    """E17 本体异常：未知模式名（内置名精确匹配，大小写不放宽）。

    适配层自持的 ``SessionHeaderModeConfigError``（继承 ``ValueError``，与装配层
    ``ConfigError`` 同源）；装配函数将其翻译为 ``ConfigError``（§8 E17，M3 验）。
    """
    # 文案里的取值是 `{name!r}`：按 repr 钉，空名与空白名也有约束（此前 `re.escape("")` 恒真，测试团队 FEAT-043b 草稿 05）
    with pytest.raises(SessionHeaderModeConfigError, match=re.escape(repr(name))):
        filter_session_headers({"authorization": "x"}, name)
    del name


def test_duplicate_registration_of_same_name_raises_value_error() -> None:
    register_session_header_mode("duplicate-probe", lambda h: dict(h))
    with pytest.raises(ValueError):
        register_session_header_mode("duplicate-probe", lambda h: {})


@pytest.mark.parametrize("name", ["sensitive-excluded", "none"], ids=["builtin-1", "builtin-2"])
def test_registration_of_built_in_names_is_refused(name: str) -> None:
    """内置名先于登记表判定：接受与内置重名的登记会让补丁以为改掉了内置

    模式、实际静默失效——直接拒绝，不留静默面。
    """
    with pytest.raises(ValueError):
        register_session_header_mode(name, lambda h: dict(h))
    # 拒绝后内置行为不变
    result = filter_session_headers({"authorization": "x", "a": "b"}, name)
    assert result == ({} if name == "none" else {"a": "b"})
    del name


def test_registered_names_match_exactly_as_registered() -> None:
    """登记名按登记原文精确匹配（详设未声明大小写归一，不自行放宽）。"""
    register_session_header_mode("CASE-PROBE", lambda h: dict(h))
    result = filter_session_headers(_mixed_case_headers(), "CASE-PROBE")
    assert result == _mixed_case_headers()
    with pytest.raises(SessionHeaderModeConfigError):
        filter_session_headers({"a": "b"}, "case-probe")
    with pytest.raises(ValueError):
        register_session_header_mode("CASE-PROBE", lambda h: {})


def test_filter_does_not_mutate_its_input() -> None:
    headers = _mixed_case_headers()
    snapshot = dict(headers)
    filter_session_headers(headers, "sensitive-excluded")
    filter_session_headers(headers, "none")
    assert headers == snapshot


def test_no_bootstrap_import_anywhere_in_the_module() -> None:
    """模块不引 bootstrap（适配层不得反向依赖装配层，依赖方向门禁）：

    异常自持于本模块（SkillHubConfigError 先例），E17 的 ConfigError 翻译
    发生在装配层。本条用语法树读模块源码钉住这一形态，不依赖导入顺序。
    """
    import agent_runtime.adapters.outbound.remote.session_headers as m

    source = Path(m.__file__).read_text(encoding="utf-8")
    tree = ast.parse(source)
    offenders = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            offenders += [a.name for a in node.names if "bootstrap" in a.name]
        elif isinstance(node, ast.ImportFrom):
            module = node.module or ""
            # `from agent_runtime import bootstrap` 导入的是子包本身：导入名一并判
            offenders += [t for t in (module, *(f"{module}.{a.name}" for a in node.names)) if "bootstrap" in t]
    assert not offenders, f"模块引用了 bootstrap：{offenders}"
