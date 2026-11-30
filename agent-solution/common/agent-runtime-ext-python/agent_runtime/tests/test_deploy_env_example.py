# coding: utf-8
"""`deploy/.env.example` 与代码不漂移的判据。

## 它守什么

样例文件是部署方照抄的依据。抄了一个代码不读的名字，现象是「配了没生效、不报错、
不告警」——升级场景里最危险的形态。故三部分各锁一条：

| 部分 | 锁什么 | 事实源 |
|---|---|---|
| 宿主旋钮 | 名字集合 == 参考宿主实际 `os.environ.get` 的 `RUNTIME_*` | `deploy/host_app.py` 源码 |
| runtime 配置 | 每个 `OPENJIUWEN__SERVICE__*` 都能绑到配置字段，且真绑得上值 | 配置类的字段面 + `ConfigLoader` 实跑 |
| 存量去向 | 分组 == `env_bridge.py` 五张表；未知名一个不许混进已知组 | `env_bridge.MAPPED` 等 |

与存量 `.env.example` 的逐项对照另在 `test_deploy_env_example_vs_legacy.py`——
那份依赖临时导出的存量副本，未导出时整体跳过；本文件不依赖存量，任何环境都判。

## 文件格式约定

`# @section <名>` 标记分组；`KEY=value` 是生效项，行首 `#KEY=value`（井号后不带空格）
是默认不设置的项；`# 文字` 是说明。判据按这三种形态解析，故井号后的空格是有语义的。
"""

from __future__ import annotations

import collections.abc
import dataclasses
import os
import pathlib
import re
import typing

import pytest

from agent_runtime.adapters.outbound.cache_redis.factory import CacheConfig
from agent_runtime.bootstrap.cache_wiring import _Section as _MiddlewareSection
from agent_runtime.bootstrap.config.loader import DEFAULT_ENV_PREFIX, ConfigLoader
from agent_runtime.bootstrap.config.runtime_config import ExtensionConfig, RuntimeConfig
from agent_runtime.bootstrap.legacy_compat import entrypoint, env_bridge, host_agent
from agent_runtime.ports.skill_hub import SkillHubConfig

ROOT = pathlib.Path(__file__).resolve().parents[2]
EXAMPLE = ROOT / "deploy" / ".env.example"
HOST_APP = ROOT / "deploy" / "host_app.py"

_SECTION_MARK = re.compile(r"^# @section (\S+)\s*$")
_ENTRY = re.compile(r"^(#?)([A-Za-z_][A-Za-z0-9_]*)=(.*)$")

EXPECTED_SECTIONS = frozenset(
    {
        "host",
        "runtime",
        "legacy-entry",
        "legacy:mapped",
        "legacy:host-owned",
        "legacy:agent-owned",
        "legacy:not-adopted",
        "legacy:agent-only",
    }
)


@dataclasses.dataclass(frozen=True)
class Entry:
    """样例里的一行：名字、值、是否生效、行号。"""

    name: str
    value: str
    active: bool
    line_no: int


def parse_example(path: pathlib.Path = EXAMPLE) -> dict[str, list[Entry]]:
    """按 `# @section` 分组解析样例。分组标记之前出现的条目归 `<none>`，由判据拒绝。"""
    sections: dict[str, list[Entry]] = {}
    current = "<none>"
    for line_no, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        mark = _SECTION_MARK.match(raw)
        if mark:
            current = mark.group(1)
            sections.setdefault(current, [])
            continue
        entry = _ENTRY.match(raw)
        if entry:
            sections.setdefault(current, []).append(
                Entry(entry.group(2), entry.group(3), entry.group(1) == "", line_no)
            )
    return sections


def _names(section: list[Entry]) -> set[str]:
    return {e.name for e in section}


def _field_paths(cls: type, prefix: str = "", depth: int = 0) -> set[str]:
    """展开配置类的完整键路径；映射类型的下一级用 `*` 占位（与 `tools/config_example_guard.py` 同规则）。"""
    out: set[str] = set()
    if depth > 8 or not dataclasses.is_dataclass(cls):
        return out
    hints = typing.get_type_hints(cls)
    for f in dataclasses.fields(cls):
        path = f"{prefix}{f.name}"
        out.add(path)
        ann = hints.get(f.name, f.type)
        origin = typing.get_origin(ann)
        if origin is not None and origin in (dict, typing.Mapping, collections.abc.Mapping):
            args = typing.get_args(ann)
            out.add(f"{path}.*")
            if len(args) == 2 and isinstance(args[1], type) and dataclasses.is_dataclass(args[1]):
                out |= _field_paths(args[1], f"{path}.*.", depth + 1)
            continue
        for cand in (ann, *typing.get_args(ann)):
            if isinstance(cand, type) and dataclasses.is_dataclass(cand):
                out |= _field_paths(cand, path + ".", depth + 1)
    return out


def _pattern_covers(pattern: str, parts: list[str]) -> bool:
    """一条通配模式盖不盖得住这个键的分段。"""
    fields = pattern.split(".")
    if len(fields) != len(parts):
        return False
    return all(a in ("*", b) for a, b in zip(fields, parts, strict=True))


def _matches(path: str, known: set[str]) -> bool:
    if path in known:
        return True
    parts = path.split(".")
    return any(_pattern_covers(pattern, parts) for pattern in known)


# ── 形态 ────────────────────────────────────────────────────────────


def test_every_entry_sits_under_a_documented_section() -> None:
    """八个分组一个不多一个不少；分组标记之前不许有条目；同名不许跨组出现。"""
    sections = parse_example()
    assert "<none>" not in sections, "分组标记之前出现了条目"
    assert set(sections) == set(EXPECTED_SECTIONS), sorted(set(sections) ^ EXPECTED_SECTIONS)
    seen: dict[str, str] = {}
    for name, entries in sections.items():
        for e in entries:
            assert e.name not in seen, f"{e.name} 同时出现在 {seen[e.name]} 与 {name}"
            seen[e.name] = name


def test_entries_are_env_file_safe() -> None:
    """等号两侧无空格、无行内注释——`--env-file` 不剥行内注释，会把它当成值的一部分。"""
    for raw in EXAMPLE.read_text(encoding="utf-8").splitlines():
        if not _ENTRY.match(raw):
            continue
        name, _, value = raw.lstrip("#").partition("=")
        assert name == name.strip(), f"等号前有空格：{raw!r}"
        assert not value.startswith(" "), f"等号后有空格：{raw!r}"
        assert " #" not in value, f"行内注释会进值：{raw!r}"


# ── 一、宿主旋钮 ───────────────────────────────────────────────────


def _knobs_read_by_reference_host() -> set[str]:
    text = HOST_APP.read_text(encoding="utf-8")
    return set(re.findall(r'os\.environ\.get\(\s*"(RUNTIME_[A-Z0-9_]+)"', text))


def test_host_section_equals_the_knobs_the_reference_host_reads() -> None:
    """样例的宿主旋钮集合 == `deploy/host_app.py` 实际 `os.environ.get` 的 `RUNTIME_*`。

    多一个：样例写了宿主不读的名字；少一个：宿主新增旋钮没进样例。两个方向都转红。
    """
    declared = _names(parse_example()["host"])
    read = _knobs_read_by_reference_host()
    assert read, "没从参考宿主源码里找到任何 RUNTIME_* 读取——判据前提被破坏"
    assert declared == read, {
        "样例多出": sorted(declared - read),
        "样例缺少": sorted(read - declared),
    }


def test_legacy_entry_section_is_the_factory_override_of_the_compat_entrypoint() -> None:
    """兼容入口自己的两项——宿主工厂指向与宿主 Agent 导入名——名字与默认值都取自源码，不手抄。"""
    entries = {e.name: e.value for e in parse_example()["legacy-entry"]}
    assert set(entries) == {entrypoint.APP_FACTORY_ENV, host_agent.LEGACY_AGENT_MODULE_ENV}
    assert entries[entrypoint.APP_FACTORY_ENV] == entrypoint.DEFAULT_APP_FACTORY
    assert entries[host_agent.LEGACY_AGENT_MODULE_ENV] == host_agent.DEFAULT_LEGACY_AGENT_MODULE


# ── 二、runtime 配置 ───────────────────────────────────────────────


def _runtime_target(name: str) -> tuple[str, set[str]]:
    """把环境变量名映射到「配置路径 + 该路径所在类的字段面」。

    参考宿主按段绑定：`SKILL_HUB__*` 绑 `SkillHubConfig`、`MIDDLEWARE__*` 绑 `CacheConfig`，
    其余绑 `RuntimeConfig`。这个分派与 `deploy/host_app.py` 的三处 `ConfigLoader` 调用一致。
    """
    head = DEFAULT_ENV_PREFIX + "__"
    assert name.startswith(head), name
    #: 下标提成变量，切片才是简单形态——复杂下标会让格式化器在冒号前加空格，
    #: 而上游 CodeCheck 判「冒号前有空格」。
    head_len = len(head)
    parts = [p.lower() for p in name[head_len:].split("__") if p]
    if parts[0] == "skill_hub":
        return ".".join(parts[1:]), _field_paths(SkillHubConfig)
    if parts[0] == "middleware":
        return ".".join(parts[1:]), _field_paths(CacheConfig)
    return ".".join(parts), _field_paths(RuntimeConfig)


def _skill_hub_prefix_of_reference_host() -> str:
    """技能中心段的环境变量前缀从参考宿主源码取，不手抄——宿主改前缀，这里跟着变。"""
    m = re.search(
        r'_SKILL_HUB_ENV_PREFIX\s*=\s*"([A-Z0-9_]+)"', HOST_APP.read_text(encoding="utf-8")
    )
    assert m, "参考宿主里找不到技能中心前缀定义——判据前提被破坏"
    return m.group(1)


def test_runtime_section_names_resolve_to_declared_config_fields() -> None:
    """每个 `OPENJIUWEN__SERVICE__*` 都对应配置类里真实存在的字段路径。

    `CONFIG_FILE` 不是配置字段，是参考宿主读的文件路径——单独核它在宿主源码里被读。
    """
    host_text = HOST_APP.read_text(encoding="utf-8")
    bad: list[str] = []
    for e in parse_example()["runtime"]:
        if e.name == "OPENJIUWEN__SERVICE__CONFIG_FILE":
            assert f'"{e.name}"' in host_text, "参考宿主不读 CONFIG_FILE 了，样例要跟着改"
            continue
        path, known = _runtime_target(e.name)
        if not _matches(path, known):
            bad.append(f"{e.name} → {path}")
    assert not bad, bad


def test_runtime_section_values_bind_through_the_loader(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """把样例的 runtime 项全部装进环境，三段各自绑定后读回样例里写的值。

    只核名字存在还不够——名字对了、值绑不进去（类型转不动、层级差一层）同样是静默失效。
    """
    for e in parse_example()["runtime"]:
        if e.name == "OPENJIUWEN__SERVICE__CONFIG_FILE":
            continue
        monkeypatch.setenv(e.name, e.value)
    for name in list(os.environ):
        if name.startswith("RUNTIME__"):
            monkeypatch.delenv(name)

    runtime = ConfigLoader().load(RuntimeConfig)
    assert runtime.lifecycle.shutdown_timeout_s == 30
    assert runtime.lifecycle.init_fail_fast is True
    # 值也要核：此前只核键名，而两个条目绑成的是裸字典（`.impl` 一读就抛），这条照样绿。
    # 样例里两项都是「默认不设置」的空值，绑出来应是留空的扩展点选型。
    assert dict(runtime.extensions) == {
        "handler": ExtensionConfig(impl=""),
        "cache": ExtensionConfig(impl=""),
    }

    middleware = ConfigLoader().load(_MiddlewareSection).middleware
    assert middleware.endpoint_type == "standalone"
    assert middleware.standalone.host == "127.0.0.1"
    assert middleware.standalone.port == 6379
    assert middleware.retry.max_attempts == 3
    assert middleware.retry.base_delay_s == pytest.approx(0.05)

    hub = ConfigLoader(env_prefix=_skill_hub_prefix_of_reference_host()).load(SkillHubConfig)
    assert hub.enabled is False
    assert hub.fetch.page_size == 200
    assert hub.retry.max_attempts == 120
    assert hub.local_dir == "/var/lib/agent-runtime/skills"


# ── 三、存量去向 ───────────────────────────────────────────────────


def test_legacy_sections_equal_the_env_bridge_tables() -> None:
    """四个已知组与 `env_bridge.py` 的四张表逐一相等；「随宿主 Agent 走」一组不得含任何已知名。

    表里加一项而样例没跟上、或样例把一项放错组，都转红。
    """
    sections = parse_example()
    expected = {
        "legacy:mapped": set(env_bridge.MAPPED),
        "legacy:host-owned": set(env_bridge.HOST_OWNED),
        "legacy:agent-owned": set(env_bridge.AGENT_OWNED),
        "legacy:not-adopted": set(env_bridge.NOT_ADOPTED),
    }
    for section, table in expected.items():
        declared = _names(sections[section])
        assert declared == table, {
            section: {"样例多出": sorted(declared - table), "样例缺少": sorted(table - declared)}
        }
    agent_only = _names(sections["legacy:agent-only"])
    assert agent_only, "「随宿主 Agent 走」一组为空——判据前提被破坏"
    assert env_bridge.unknown_legacy_names(agent_only) == sorted(agent_only), sorted(
        agent_only & env_bridge.KNOWN
    )


def test_not_adopted_entries_are_left_unset_in_the_example() -> None:
    """不承接的五项在样例里必须是默认不设置——设置了兼容入口会告警，样例不该自带告警。"""
    for e in parse_example()["legacy:not-adopted"]:
        assert not e.active, f"{e.name} 在样例里是生效项"
