# coding: utf-8

"""配置基座的判据（Feat-Func-000b §4.3 的 K9、K10）。

## 判什么

此前各处配置对象由装配方手工构造：没有环境变量覆盖，配置写错时报出的是一个
不知道出自哪个字段的类型错误。

本组钉住三件：**字段路径**必须出现在错误消息里、环境变量覆盖文件值、
机密值的字符串化经遮蔽。

## 期望值来源

我方详设 §4.3 的 K9「支持嵌套结构、环境变量覆盖；非法值在启动时报出字段路径」
与 K10「机密值的字符串化形式经遮蔽；支持从机密目录读取」。**不由被测代码推出**。

## 怎样才会失败

- 错误消息不带字段路径 → 路径那几条转红
- 合并顺序反了 → 覆盖那条转红
- 布尔用内建转换 → 假值那条转红（非空字符串 "false" 会成真）
"""
from __future__ import annotations

import json
import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import Mapping

import pytest

from agent_runtime.bootstrap.config.loader import (
    ConfigError,
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.ports.secret import SecretValue
from agent_runtime.tests._dev_local_marker import TEST_SENSITIVE_MARKER


@dataclass
class _Pool:
    max_connections: int = 16
    verify_tls: bool = True


@dataclass
class _Redis:
    host: str = "localhost"
    port: int = 6379
    password: SecretValue = field(default_factory=lambda: SecretValue(""))
    pool: _Pool = field(default_factory=_Pool)


@dataclass
class _Config:
    redis: _Redis = field(default_factory=_Redis)
    name: str = "runtime"


def _file(tmp_path: Path, data: dict) -> ConfigSource:
    path = tmp_path / "config.json"
    path.write_text(json.dumps(data), encoding="utf-8")
    return ConfigSource(kind=SourceKind.FILE, location=str(path))


# ── 字段路径必须出现在错误里 ─────────────────────────────────


def test_invalid_nested_value_reports_full_field_path(tmp_path: Path) -> None:
    """嵌套字段的非法值报出**完整路径**。

    这是本组最要紧的一条：启动期的错误信息是运维唯一的线索。
    一条「值不是整数」与一条「redis.pool.max_connections 的值 'abc' 不是整数」
    之间的差距，是十分钟与一整天。

    **这条判据能失败**：绑定时不逐层带路径立刻转红。
    """
    source = _file(tmp_path, {"redis": {"pool": {"max_connections": "不是数字"}}})

    with pytest.raises(ConfigError) as caught:
        ConfigLoader(env_prefix="NOSUCHPREFIX").load(_Config, sources=[source])

    message = str(caught.value)
    assert "redis.pool.max_connections" in message, f"错误消息缺字段路径：{message}"
    assert "不是数字" in message, f"错误消息缺实际值，运维无从判断哪里写错：{message}"


def test_wrong_shape_reports_path_too(tmp_path: Path) -> None:
    """结构不符（该是对象却给了标量）同样报路径。"""
    source = _file(tmp_path, {"redis": "应该是对象"})

    with pytest.raises(ConfigError) as caught:
        ConfigLoader(env_prefix="NOSUCHPREFIX").load(_Config, sources=[source])

    assert "redis" in str(caught.value)


def test_missing_required_field_reports_path() -> None:
    """必填项缺失报出路径。"""

    @dataclass
    class _Required:
        endpoint: str        # 无默认值 → 必填

    with pytest.raises(ConfigError) as caught:
        ConfigLoader(env_prefix="NOSUCHPREFIX").load(_Required)

    assert "endpoint" in str(caught.value)


# ── 来源合并顺序 ─────────────────────────────────────────────


def test_env_overrides_file(tmp_path: Path, monkeypatch) -> None:  # noqa: ANN001
    """环境变量**覆盖**文件值。

    反过来会让部署方无法覆盖文件里写死的值——而那正是环境变量存在的理由。

    **这条判据能失败**：调换合并顺序立刻转红。
    """
    source = _file(tmp_path, {"redis": {"host": "文件里的主机"}})
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__HOST", "环境变量里的主机")

    config = ConfigLoader().load(_Config, sources=[source])
    assert config.redis.host == "环境变量里的主机"


def test_env_nesting_uses_double_underscore(monkeypatch) -> None:  # noqa: ANN001
    """层级用双下划线分隔，**单下划线属于字段名本身**。

    用单个会把 `max_connections` 切成两层，那个字段就永远设不上。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__POOL__MAX_CONNECTIONS", "64")

    config = ConfigLoader().load(_Config)
    assert config.redis.pool.max_connections == 64


def test_merge_is_deep_not_wholesale_replacement(tmp_path: Path, monkeypatch) -> None:  # noqa: ANN001
    """嵌套对象**逐层合并**，不整体替换。

    整体替换会让部署方为了改一个字段而不得不重述整个嵌套结构。
    """
    source = _file(tmp_path, {"redis": {"host": "文件主机", "port": 6380}})
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__HOST", "环境主机")

    config = ConfigLoader().load(_Config, sources=[source])
    assert config.redis.host == "环境主机", "环境变量未生效"
    assert config.redis.port == 6380, "文件里的同级字段被整体替换掉了"


def test_missing_file_is_not_an_error(tmp_path: Path) -> None:
    """配置文件不存在时跳过，不报错。

    多环境部署里某些层的配置文件本就可选。
    """
    source = ConfigSource(kind=SourceKind.FILE, location=str(tmp_path / "不存在.json"))
    config = ConfigLoader(env_prefix="NOSUCHPREFIX").load(_Config, sources=[source])
    assert config.redis.host == "localhost"


# ── 布尔值 ───────────────────────────────────────────────────


@pytest.mark.parametrize("text", ["false", "FALSE", "0", "no", "off"])
def test_falsy_strings_are_parsed_as_false(text: str, monkeypatch) -> None:  # noqa: ANN001
    """环境变量里的假值字符串被正确解析为假。

    **这是最隐蔽的一类配置事故**：环境变量的值总是字符串，而非空字符串在内建
    转换下一律为真——`"false"` 会变成真，且不报任何错。

    **这条判据能失败**：改用内建布尔转换立刻转红。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__POOL__VERIFY_TLS", text)

    config = ConfigLoader().load(_Config)
    assert config.redis.pool.verify_tls is False, f"{text!r} 被解析成了真"


@pytest.mark.parametrize("text", ["true", "1", "yes", "on"])
def test_truthy_strings_are_parsed_as_true(text: str, monkeypatch) -> None:  # noqa: ANN001
    """真值字符串同样被正确解析。"""
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__POOL__VERIFY_TLS", text)
    assert ConfigLoader().load(_Config).redis.pool.verify_tls is True


def test_unrecognized_boolean_reports_path_and_accepted_values(monkeypatch) -> None:  # noqa: ANN001
    """无法识别的布尔值报出路径与**可用取值**。

    只说「不是布尔值」会让人猜该写什么；列出可用取值省掉一次查文档。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__POOL__VERIFY_TLS", "也许吧")

    with pytest.raises(ConfigError) as caught:
        ConfigLoader().load(_Config)

    message = str(caught.value)
    assert "redis.pool.verify_tls" in message
    assert "true" in message.lower(), "错误消息应列出可用取值"


# ── 机密值 ───────────────────────────────────────────────────


def test_secret_field_is_wrapped_and_masked(tmp_path: Path) -> None:
    """机密字段包装为机密值类型，字符串化经**遮蔽**。

    权威 `FEAT-003:44` MUST：密码、密钥、令牌、凭据密文或解密后的敏感值
    **不得在日志中输出**；`FEAT-003:173` 要求实现保证密码类配置不进入启动、
    错误与诊断输出；`FEAT-003:81` 是同一要求在启动打印场景下的场景化表述。

    配置对象被整体打印到日志是常见操作；不遮蔽则口令随之外泄。

    **这条判据能失败**：把机密字段按普通字符串绑定立刻转红。
    """
    source = _file(tmp_path, {"redis": {"password": TEST_SENSITIVE_MARKER}})

    config = ConfigLoader(env_prefix="NOSUCHPREFIX").load(_Config, sources=[source])

    assert isinstance(config.redis.password, SecretValue)
    assert TEST_SENSITIVE_MARKER not in str(config.redis.password)
    assert TEST_SENSITIVE_MARKER not in repr(config)


def test_secret_dir_keeps_credentials_out_of_config_file(tmp_path: Path) -> None:
    """机密目录：**一个文件一个值**，文件名即字段路径。

    这是容器编排注入机密的通行形态，它让机密不必进入配置文件——
    配置文件会进版本库，而机密不该。
    """
    secret_dir = tmp_path / "secrets"
    secret_dir.mkdir()
    (secret_dir / "redis.password").write_text("来自机密目录\n", encoding="utf-8")

    config = ConfigLoader(env_prefix="NOSUCHPREFIX").load(
        _Config, sources=[ConfigSource(kind=SourceKind.SECRET_DIR, location=str(secret_dir))]
    )

    assert config.redis.password.reveal() == "来自机密目录", "尾部空白应被去掉"
    assert "来自机密目录" not in str(config.redis.password)


def test_unreadable_secret_file_is_skipped_not_fatal(tmp_path: Path) -> None:
    """机密目录里的子目录等非文件项被跳过，不影响其余。

    一个异常项不该让整个进程起不来。
    """
    secret_dir = tmp_path / "secrets"
    secret_dir.mkdir()
    (secret_dir / "子目录").mkdir()
    (secret_dir / "redis.host").write_text("正常读到", encoding="utf-8")

    config = ConfigLoader(env_prefix="NOSUCHPREFIX").load(
        _Config, sources=[ConfigSource(kind=SourceKind.SECRET_DIR, location=str(secret_dir))]
    )
    assert config.redis.host == "正常读到"


def test_env_overrides_secret_dir(tmp_path: Path, monkeypatch) -> None:  # noqa: ANN001
    """合并顺序：文件 → 机密目录 → 环境变量，后者覆盖前者。"""
    secret_dir = tmp_path / "secrets"
    secret_dir.mkdir()
    (secret_dir / "redis.host").write_text("机密目录的值", encoding="utf-8")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__HOST", "环境变量的值")

    config = ConfigLoader().load(
        _Config, sources=[ConfigSource(kind=SourceKind.SECRET_DIR, location=str(secret_dir))]
    )
    assert config.redis.host == "环境变量的值"


def test_unknown_configuration_keys_are_warned_not_swallowed(tmp_path: Path, caplog) -> None:
    """配置里的未知键**记告警**，绑定照常成功。

    宿主把配置项拼错时（多一个下划线、驼峰写成蛇形、放错层级），绑定只遍历
    声明字段，未知键从头到尾没被看见过——配置文件看起来配了，跑的是默认值。
    这条告警是它唯一的痕迹。

    **发现它的过程本身说明问题**：是在给另一条缺陷做变异验证时撞见的——
    把字段改名后，配置文件里的旧键被无声丢弃，只有属性访问才暴露。

    **是告警不是拒绝**：权威只要求「未声明的字段必须有可解释的默认值」，
    没规定未知键的处置；上游是 Spring Boot 的宽松绑定，同样不拒未知键。
    单方面加严会让本可启动的部署起不来，那比拼错配置更重。

    **这条判据能失败**：去掉告警，`caplog` 里找不到那个键名，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        config = ConfigLoader().load(
            _Config, sources=[_file(tmp_path, {"name": "svc", "nmae": "拼错的键"})]
        )

    assert config.name == "svc", "已声明的键仍须正常绑定"
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "nmae" in logged, f"拼错的键没被告警点名：{logged}"


def test_unknown_keys_do_not_fail_the_binding(tmp_path: Path) -> None:
    """未知键不得让绑定失败——这一面与上一条一起把行为夹住。

    只锁「有告警」时，把告警改成抛异常同样满足；而那会让多环境部署里
    「同一份配置多个组件各取所需」的常见形态整个起不来。

    **这条判据能失败**：把告警改成抛 `ConfigError`，本条转红。
    """
    config = ConfigLoader().load(
        _Config, sources=[_file(tmp_path, {"完全不认识的键": {"x": 1}})]
    )
    assert config.name == "runtime", "未知键不该影响其余字段取默认值"


def test_unknown_keys_are_reported_with_their_nesting_path(tmp_path: Path, caplog) -> None:
    """嵌套层里的未知键，告警要带**那一层的路径**。

    只报键名时，`host` 这种常见名字在多层配置里指不出是哪一层写错了——
    而绑定本来就一路带着字段路径往下走，用得上。

    **这条判据能失败**：把告警里的 path 去掉，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        ConfigLoader().load(
            _Config, sources=[_file(tmp_path, {"redis": {"hostt": "127.0.0.1"}})]
        )

    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "redis" in logged and "hostt" in logged, f"告警没带嵌套路径：{logged}"


# ── 宽松绑定：横杠、驼峰、下划线是同一个键 ─────────────────────
#
# 权威 YAML 一律写横杠（`openjiuwen.service.a2a.push-notifications`），
# 上游 Spring Boot 的宽松绑定按规范形式匹配。本仓此前逐字匹配字段名，
# 于是**照权威文档部署的配置一个都绑不上**：实测加载出默认值、只留一条未知键告警。
# 社区评审 2026-09-23 指出，当场复现。
#
# 这一类不是一个键：配置数据类 15 个、字段 65 个，其中 37 个名字带下划线、
# 在权威 YAML 里写成横杠。故判的是**绑定规则**，不是某个键的别名。


@pytest.mark.parametrize(
    "spelling", ["max-connections", "maxConnections", "max_connections", "MAX_CONNECTIONS"],
)
def test_authority_spellings_all_bind_to_the_same_field(tmp_path: Path, spelling: str) -> None:
    """四种拼法绑同一个字段——与上游 Spring Boot 的宽松绑定同语义。

    **这条判据能失败**：把 `_bind` 改回按字段名逐字匹配，横杠、驼峰、大写三种转红。
    """
    config = ConfigLoader().load(
        _Config, sources=[_file(tmp_path, {"redis": {"pool": {spelling: 42}}})]
    )
    assert config.redis.pool.max_connections == 42, f"{spelling} 没绑上"


def test_the_authority_spelling_turns_the_push_capability_switch_on(tmp_path: Path) -> None:
    """**用权威原样的拼法**打开完成回调开关——评审明确要求补的就是这一条。

    与上一条的分工：上一条判通用规则、用的是判据自带的模型；本条判的是
    权威文档里那个真实的键落在真实的配置模型上。规则对而这个键仍不生效
    （比如哪天给 `A2AConfig` 单独加了一层处理），只有本条看得见。

    **这条判据能失败**：把 `_bind` 改回逐字匹配，本条转红（实测加载出 False）。
    """
    from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig

    path = tmp_path / "authority.yaml"
    path.write_text(
        "openjiuwen:\n  service:\n    a2a:\n      push-notifications: true\n",
        encoding="utf-8",
    )
    config = ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))]
    )
    assert config.a2a.push_notifications is True, (
        "照权威 YAML 写的 `push-notifications` 没把开关打开——"
        "按权威部署的系统会静默关着回调"
    )


def test_two_spellings_in_one_source_warn_but_still_start(tmp_path: Path, caplog) -> None:
    """同一来源里写了同一项的多种拼法：**记告警、取文档顺序最后一条，不拒绝启动**。

    上一版在这里抛错，那是单方面加严。上游 Spring 的宽松绑定没有重复拼法检测，
    本加载器对未知配置键的既有处理也是同一个结论：
    单方面加严会让本可启动的部署起不来，而那比拼错配置更重。

    「配了却没生效」这个原始形状由告警消灭：告警把两种拼法与最终取值一起列出来。

    **这条判据能失败**：改回抛 `ConfigError`，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        config = ConfigLoader().load(
            _Config,
            sources=[_file(tmp_path, {"redis": {"pool": {
                "max-connections": 1, "max_connections": 2}}})],
        )
    assert config.redis.pool.max_connections == 2, "多种拼法并存时该取文档顺序最后一条"
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "max-connections" in logged and "max_connections" in logged, f"告警没列全：{logged}"
    assert "未声明的键" not in logged, (
        f"落选的拼法被重复报成未声明的键，运维会以为它没人读：{logged}")


def test_an_env_override_of_an_authority_spelled_key_still_starts(
    tmp_path: Path, monkeypatch, caplog
) -> None:
    """**配置文件按权威写横杠、环境变量覆盖**——部署时最常用的那条路必须通。

    文件里的键是 `max-connections`，环境变量读进来的键一律是蛇形，两者按逐字比对
    是两个键；合并后并存，于是下游把它看成「同一字段被两种拼法同时配置」。
    2026-09-23 本仓刚加宽松绑定时就是这个形态：实测**进程拒绝启动**，
    已复现。65 个配置字段里 37 个名字带下划线，全都暴露在这个面上。

    **这条判据能失败**：`_deep_merge` 改回按逐字比对同键，本条转红。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__POOL__MAX_CONNECTIONS", "99")
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        config = ConfigLoader().load(
            _Config, sources=[_file(tmp_path, {"redis": {"pool": {"max-connections": 1}}})]
        )
    assert config.redis.pool.max_connections == 99, (
        "环境变量没能覆盖文件里按权威拼法写的同一项——"
        "而那正是环境变量存在的理由（本类文档串逐字写着这一条）")
    #: **取值对还不够，必须断言它没被当成「重复拼法」**。
    #:
    #: 只断取值时这条判据分辨不出合并那一步有没有归并：两个键并存时，
    #: 绑定期的「取文档顺序最后一条」恰好也会取到环境变量那条——**靠的是
    #: 字典插入顺序碰对的**，而告警照发。实测过：把合并改回逐字比对，
    #: 只断取值的那一版仍然全绿。
    #:
    #: 后果不是噱头：37 个字段都带下划线，**每一个用环境变量覆盖的部署
    #: 每次启动都会刷一条「配重了」的假告警**，真正拼错的那条淹在里面。
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "被多种拼法同时配置" not in logged, (
        f"环境变量覆盖被误报成重复配置——它是覆盖，不是重复：{logged}")


def test_a_non_string_yaml_key_does_not_escape_the_error_contract(tmp_path: Path) -> None:
    """非字符串的配置键**不得抛出加载器契约之外的异常**。

    YAML 1.1 把裸的 `on`/`off`/`yes`/`no` 解析成布尔键。键归一化那一步若直接
    `.lower()`，抛的是 `AttributeError`；未知键告警若直接 `sorted()`／`join`，
    抛的是 `TypeError`——两者都不是本加载器声明的 `ConfigError`，
    按契约捕获配置错误的调用方一个都接不住。已复现。

    **同层还要有一个正常键**：只写那个布尔键时，排序与拼接都只有一个元素，
    类型冲突不会触发——那样的判据看着绿，其实什么都没测到。

    **这条判据能失败**：键归一化去掉 `str(...)`，本条转红。
    """
    #: **必须走 YAML 文件，不能用 `_file()`**：那个辅助件用 JSON 序列化，
    #: 而 JSON 的对象键只能是字符串，`True` 会被写成 `"true"`——
    #: 造不出非字符串键，判据当场变成假绿。
    path = tmp_path / "nonstr.yaml"
    path.write_text("redis:\n  on: true\n  host: h\n", encoding="utf-8")
    config = ConfigLoader().load(
        _Config, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))]
    )
    assert config.redis.host == "h", "同层有非字符串键时，正常键也该照常绑上"


def test_a_bound_key_is_not_reported_as_unknown(tmp_path: Path, caplog) -> None:
    """按权威拼法写的键既然绑上了，就不该再被列进「未声明的键」告警。

    否则一份完全正确的权威配置每次启动都刷一屏告警，真正拼错的那条淹在里面。

    **这条判据能失败**：让告警仍按字段名逐字比，本条转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        ConfigLoader().load(
            _Config, sources=[_file(tmp_path, {"redis": {"pool": {"verify-tls": False}}})]
        )
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "verify-tls" not in logged, f"绑上的键仍被当成未知键：{logged}"


# ── 跨来源合并：只对声明的字段归一拼法，用户数据逐字保留 ─────────────


@dataclass
class _WithHeaders:
    redis: _Redis = field(default_factory=_Redis)
    headers: Mapping[str, str] = field(default_factory=dict)


def _named_file(tmp_path: Path, name: str, data: dict) -> ConfigSource:
    path = tmp_path / name
    path.write_text(json.dumps(data), encoding="utf-8")
    return ConfigSource(kind=SourceKind.FILE, location=str(path))


def test_user_map_keys_are_merged_verbatim_across_sources(tmp_path: Path) -> None:
    """字典字段里的键是用户数据，跨来源合并时**逐字保留**，不按字段名的规则归一。

    `X-Auth-Token` 与 `x_auth_token` 是两个不同的请求头名。此前合并对每一层都按规范形式
    比对，后一个来源里的 `x_auth_token` 会把前一个来源的 `X-Auth-Token` 删掉（已实测）。**能失败**：合并改回对所有层都按规范形式比对，本条转红。
    """
    config = ConfigLoader().load(
        _WithHeaders,
        sources=[
            _named_file(tmp_path, "a.json", {"headers": {"X-Auth-Token": "a"}}),
            _named_file(tmp_path, "b.json", {"headers": {"x_auth_token": "b"}}),
        ],
    )
    assert dict(config.headers) == {"X-Auth-Token": "a", "x_auth_token": "b"}, config.headers


def test_two_spellings_in_a_later_source_are_not_silently_collapsed(tmp_path: Path, caplog) -> None:
    """后到的来源内部写了同一字段的两种拼法：两条都进到绑定那一步，**记告警**，不在合并里互相吞掉。

    此前合并把后到来源里的第二种拼法与刚写入的第一种按规范形式比对、删掉第一种，
    于是同样的输入放在单一来源里告警、放在第二个来源里静默——行为取决于分了几层来源。
    **能失败**：合并改回与本次新写入的键也比对，本条转红（告警消失）。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        config = ConfigLoader().load(
            _Config,
            sources=[
                _named_file(tmp_path, "a.json", {"redis": {"pool": {"max_connections": 1}}}),
                _named_file(tmp_path, "b.json",
                            {"redis": {"pool": {"max-connections": 2, "max_connections": 3}}}),
            ],
        )
    assert config.redis.pool.max_connections == 3
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "max-connections" in logged and "max_connections" in logged, f"没有告警：{logged!r}"


def test_a_declared_field_is_still_merged_by_canonical_spelling_across_sources(tmp_path: Path) -> None:
    """声明的字段跨来源仍按规范形式合并：文件写横杠、后一个来源写蛇形，后者覆盖前者。"""
    config = ConfigLoader().load(
        _Config,
        sources=[
            _named_file(tmp_path, "a.json", {"redis": {"pool": {"max-connections": 1}}}),
            _named_file(tmp_path, "b.json", {"redis": {"pool": {"max_connections": 5}}}),
        ],
    )
    assert config.redis.pool.max_connections == 5


@pytest.mark.parametrize(
    "later",
    [
        {"max_connections": 3, "max-connections": 2},   # 与前一来源同名的拼法在前
        {"max-connections": 2, "max_connections": 3},   # 与前一来源同名的拼法在后
    ],
)
def test_two_spellings_in_a_later_source_warn_in_either_order(
    tmp_path: Path, caplog, later: dict
) -> None:
    """后到来源内部的两种拼法，**两种书写顺序都要告警**，两个值都不得在合并里消失。

    只测一种顺序时漏掉过这一形：后到来源里先写与前一来源同名的拼法、再写另一种，
    前者先覆盖同名键，随后被后者当成旧拼法删掉，值静默丢失。
    **能失败**：合并判旧拼法时不排除本次写入过的键，第一个参数转红。
    """
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.config.loader"):
        ConfigLoader().load(
            _Config,
            sources=[
                _named_file(tmp_path, "a.json", {"redis": {"pool": {"max_connections": 1}}}),
                _named_file(tmp_path, "b.json", {"redis": {"pool": later}}),
            ],
        )
    logged = " ".join(r.getMessage() for r in caplog.records)
    assert "max-connections" in logged and "max_connections" in logged, f"没有告警：{logged!r}"
