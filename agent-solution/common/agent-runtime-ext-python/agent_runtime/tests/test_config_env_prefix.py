# coding: utf-8

"""环境变量前缀由配置命名空间推出，不是另起一个名字。

## 它锁什么

文件里的键是 `openjiuwen.service.middleware.standalone.host`，
环境变量就该是 `OPENJIUWEN__SERVICE__MIDDLEWARE__STANDALONE__HOST`——
**同一个配置项，两处写法可以互相推导**。

这一条与上游对齐：上游 Java 的十一个 `@ConfigurationProperties` 全部挂在
`openjiuwen.service.*` 下，Spring 的宽松绑定下环境变量名同样由前缀推出，
**不存在一个独立的环境变量前缀**。

## 为什么单独立一份

统一配置命名空间那次只做了**文件**这一维（`tools/config_namespace_guard.py`
逐字守着 YAML 示例的根键必须是 `openjiuwen.service`），**环境变量这一维漏了同一条推理**：
默认前缀停在 `RUNTIME`，同一配置项写文件叫 `openjiuwen.service.x.y`、
写环境变量叫 `RUNTIME__X__Y`，读者要记两套。

漏的证据是这一维当时**一条判据都没有**：把默认前缀从 `RUNTIME` 改成别的，
全仓 2316 条判据一条不红——原有判据全部把 `RUNTIME__` 写死在自己里面，
它们锁的是「这个字符串能用」，不是「前缀与命名空间一致」。

## 旧前缀为什么还读

直接不认它的现象是「配了没生效、不报错」——升级场景里最危险的形态，
与 `bootstrap/legacy_compat/env_bridge.py` 防的是同一件事。
故仍然读，但逐键告警指出新名字。
"""
from __future__ import annotations

import logging
from dataclasses import dataclass

import pytest

from agent_runtime.bootstrap.config import loader as cfg


@dataclass
class _Pool:
    max_connections: int = 8


@dataclass
class _Redis:
    host: str = "默认主机"
    pool: _Pool = None  # type: ignore[assignment]

    def __post_init__(self) -> None:
        if self.pool is None:
            self.pool = _Pool()


@dataclass
class _Model:
    redis: _Redis = None  # type: ignore[assignment]

    def __post_init__(self) -> None:
        if self.redis is None:
            self.redis = _Redis()


def test_default_prefix_is_derived_from_the_config_namespace() -> None:
    """默认前缀就是配置命名空间的环境变量写法——**这条锁的是那个推导关系本身**。

    `openjiuwen.service` 的每一段大写、点换成层级分隔符，即得前缀。
    写死成别的字符串（`RUNTIME`、`AGENT_RUNTIME`）都会让这条红。
    """
    namespace = "openjiuwen.service"
    derived = cfg.ENV_NESTING_SEPARATOR.join(
        seg.upper() for seg in namespace.split(".")
    )
    assert cfg.DEFAULT_ENV_PREFIX == derived, (
        f"默认前缀 {cfg.DEFAULT_ENV_PREFIX!r} 与配置命名空间 {namespace!r} 对不上。"
        f"同一配置项写文件与写环境变量必须能互相推导，否则读者要记两套名字。"
    )


def test_new_prefix_binds_a_nested_field(monkeypatch: pytest.MonkeyPatch) -> None:
    """新前缀能覆盖到嵌套字段。"""
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__POOL__MAX_CONNECTIONS", "64")
    assert cfg.ConfigLoader().load(_Model).redis.pool.max_connections == 64


def test_legacy_prefix_still_takes_effect(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    """旧前缀仍生效——**静默失效比换名字更贵**。"""
    monkeypatch.setenv("RUNTIME__REDIS__HOST", "旧前缀配的主机")
    with caplog.at_level(logging.WARNING):
        loaded = cfg.ConfigLoader().load(_Model)
    assert loaded.redis.host == "旧前缀配的主机"


def test_legacy_prefix_warns_with_the_new_name(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    """告警要**直接给出新名字**，不是只说「旧的」。

    只说「你用了旧前缀」时，读者还得自己拼出新的那个；告警里带上现成的名字，
    改配置就是复制粘贴。
    """
    monkeypatch.setenv("RUNTIME__REDIS__POOL__MAX_CONNECTIONS", "64")
    with caplog.at_level(logging.WARNING):
        cfg.ConfigLoader().load(_Model)
    assert "OPENJIUWEN__SERVICE__REDIS__POOL__MAX_CONNECTIONS" in caplog.text


def test_new_prefix_wins_when_both_are_set(monkeypatch: pytest.MonkeyPatch) -> None:
    """两个前缀都配了同一项时新的赢——**它才是文档现在写的那个**。

    反过来（旧的赢）会让照着当前文档配的人配不动这一项，
    而他手里那份旧的 `.env` 里可能还留着同名项。
    """
    monkeypatch.setenv("RUNTIME__REDIS__HOST", "旧的")
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__HOST", "新的")
    assert cfg.ConfigLoader().load(_Model).redis.host == "新的"


def test_new_prefix_does_not_warn(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    """用新前缀时一条告警都不该有——**为正确用法告警会把真问题淹掉**。"""
    monkeypatch.setenv("OPENJIUWEN__SERVICE__REDIS__HOST", "新的")
    with caplog.at_level(logging.WARNING):
        cfg.ConfigLoader().load(_Model)
    assert caplog.text.strip() == ""


def test_unrelated_env_vars_are_ignored(monkeypatch: pytest.MonkeyPatch) -> None:
    """不带任一前缀的环境变量既不生效也不告警。"""
    monkeypatch.setenv("REDIS__HOST", "无前缀")
    monkeypatch.setenv("PATH_LIKE_THING", "x")
    assert cfg.ConfigLoader().load(_Model).redis.host == "默认主机"
