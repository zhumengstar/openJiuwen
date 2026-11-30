# coding: utf-8

"""`openjiuwen.service.agentcore.request-context.enabled` 的配置绑定判据（Feat-DFX-002b V13）。

## 为什么单独一组

配置段写在数据类里、装配点写在 wiring 里，两者都对了仍可能「宿主照文档写配置一个字都不
生效」——键的拼法（横杠／蛇形／环境变量名）是加载器的事，不走近真实加载器就看不出来。
本组用真 `ConfigLoader` + 真 `ConfigSource` 走三条来源：缺省、文件（横杠形与蛇形各一次）、
环境变量（含覆盖文件）、非法取值。

## 期望值来源

开关键名与缺省值逐字取自上游（Java `JiuwenCoreAgentExtHandler` 的
`request-context.enabled`，缺省 `false`）；加载器的宽松绑定语义见 `config/loader.py`
的 `_canonical_key`（与 Spring Boot 同语义）。期望值不取自被测实现的返回值反推。
"""

from __future__ import annotations

from pathlib import Path
from typing import Optional

import pytest

from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ConfigError

#: 本组专用的环境变量前缀，避免与进程里真实部署的变量串味（加载器还会读旧前缀，一并绕开）。
_ENV_PREFIX = "TEST_DFX002_FACTORY_"

#: 环境变量名由配置路径推出（`agentcore.request_context.enabled` → 大写、双下划线分层）。
_ENV_ENABLED = _ENV_PREFIX + "__AGENTCORE__REQUEST_CONTEXT__ENABLED"


def _load(tmp_path: Path, yaml_text: Optional[str] = None) -> RuntimeConfig:
    sources = ()
    if yaml_text is not None:
        path = tmp_path / "runtime.yaml"
        path.write_text(yaml_text, encoding="utf-8")
        sources = (ConfigSource(SourceKind.FILE, str(path)),)
    return ConfigLoader(env_prefix=_ENV_PREFIX).load(RuntimeConfig, sources=sources)


def test_v13_default_is_disabled():
    config = _load(Path("/nonexistent-dir"))
    assert config.agentcore.request_context.enabled is False


def test_v13_file_hyphen_form_binds(tmp_path: Path):
    config = _load(
        tmp_path,
        "openjiuwen:\n"
        "  service:\n"
        "    agentcore:\n"
        "      request-context:\n"
        "        enabled: true\n",
    )
    assert config.agentcore.request_context.enabled is True


def test_v13_file_snake_form_binds(tmp_path: Path):
    config = _load(
        tmp_path,
        "openjiuwen:\n"
        "  service:\n"
        "    agentcore:\n"
        "      request_context:\n"
        "        enabled: true\n",
    )
    assert config.agentcore.request_context.enabled is True


def test_v13_environment_variable_binds(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv(_ENV_ENABLED, "true")
    config = _load(tmp_path)
    assert config.agentcore.request_context.enabled is True


def test_v13_environment_variable_overrides_file(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    monkeypatch.setenv(_ENV_ENABLED, "false")
    config = _load(
        tmp_path,
        "openjiuwen:\n"
        "  service:\n"
        "    agentcore:\n"
        "      request-context:\n"
        "        enabled: true\n",
    )
    assert config.agentcore.request_context.enabled is False


def test_v13_default_loader_reads_the_full_production_env_name(monkeypatch: pytest.MonkeyPatch):
    """缺省前缀下就是详设 §6.2 表里的那个全名，不是只在自定前缀下成立。

    上面五条用 `TEST_DFX002_FACTORY_` 前缀，证明的是「前缀 + 双下划线分层 + 后缀」这条
    派生规则，没有证明生产用的全名。派生规则本身由 `test_config_env_prefix.py` 用
    `OPENJIUWEN__SERVICE__REDIS__POOL__MAX_CONNECTIONS` 钉住；这里把本键的全名钉住：
    `OPENJIUWEN__SERVICE__AGENTCORE__REQUEST_CONTEXT__ENABLED`。该键全新，撞上真实部署
    环境变量的风险可以忽略，仍用 monkeypatch 在用例结束后复原。
    """
    monkeypatch.setenv("OPENJIUWEN__SERVICE__AGENTCORE__REQUEST_CONTEXT__ENABLED", "true")
    config = ConfigLoader().load(RuntimeConfig, sources=())
    assert config.agentcore.request_context.enabled is True


def test_v13_invalid_value_raises_with_property_path(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    monkeypatch.setenv(_ENV_ENABLED, "maybe")
    with pytest.raises(ConfigError) as excinfo:
        _load(tmp_path)
    assert "agentcore.request_context.enabled" in str(excinfo.value), (
        "报错消息必须带属性路径，否则部署方不知道是哪个键写错了"
    )
