# coding: utf-8
"""装配层安全件构造（Feat-Func-043b 详设宿主接线表第 1/2 步，host_app 组合根）。

判据：无 security 段 → 不建（引入前行为）；有段但无端点启用目标 TLS → 不建
（参考宿主不注入认证扩展，involves 退化为 tls.enabled，安全件无可接管端点）；
任一端点 tls.enabled=true → 构造 ``OutboundSecurity``，全局 TLS 段原样透传；
解密件由调用方传入（不再解析第二次），未传时内部自解析（其他调用方行为不变）。
"""

from __future__ import annotations

import importlib
import sys
from pathlib import Path
from typing import Any

import pytest


@pytest.fixture(autouse=True)
def _host_on_path(monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[2] / "deploy"))
    yield
    sys.modules.pop("host_app", None)


def _load_host():
    sys.modules.pop("host_app", None)
    return importlib.import_module("host_app")


def _endpoint(tls_enabled: bool) -> object:
    class _Tls:
        enabled = tls_enabled

    class _Ep:
        tls = _Tls() if tls_enabled else None

    return _Ep()


def _runtime_config_with_security() -> Any:
    from agent_runtime.bootstrap.config.runtime_config import (  # noqa: PLC0415
        SecurityConfig,
    )
    from agent_runtime.ports.outbound_security import GlobalTlsSettings  # noqa: PLC0415

    class _Cfg:
        credential = None  # 无 credential 段 → 透传解密器
        security = SecurityConfig(tls=GlobalTlsSettings())

    return _Cfg()


def test_no_security_section_with_enabled_endpoint_still_builds() -> None:
    """详设接线表第 2 步不以 security 段存在为条件：端点启用目标 TLS（如只用 inline）即构造，

    全局段取缺省（§6.3）。此前没有该段就不建、下层随即以 E22 拒启，是实现偏离详设。
    """
    host_app = _load_host()

    class _Cfg:
        credential = None
        security = None

    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )

    security = host_app.build_outbound_security(_Cfg(), [_endpoint(True)])
    assert isinstance(security, OutboundSecurity)
    assert security.global_tls.enabled is False


def test_security_section_without_enabled_endpoint_builds_none() -> None:
    """详设接线表第 2 步：有段但无端点启用目标 TLS → 不建（未配置即不变）。"""
    host_app = _load_host()
    cfg = _runtime_config_with_security()
    assert host_app.build_outbound_security(cfg, [_endpoint(False)]) is None
    assert host_app.build_outbound_security(cfg, []) is None


def test_security_section_with_enabled_endpoint_builds_outbound_security() -> None:
    host_app = _load_host()
    cfg = _runtime_config_with_security()
    security = host_app.build_outbound_security(cfg, [_endpoint(False), _endpoint(True)])
    from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: PLC0415
        OutboundSecurity,
    )

    assert isinstance(security, OutboundSecurity)
    assert cfg.security is not None, "本用例的配置里显式给了 security 段"
    assert security.global_tls is cfg.security.tls  # 原样透传
    # 未传 decryptor → 内部自解析；未配置 credential.decryptor → 内建透传
    assert security.decryptor is not None  # noqa: SLF001
    assert security.decryptor.decrypt("plain", scene="x") == "plain"  # noqa: SLF001


def test_security_section_uses_passed_decryptor_without_re_resolve() -> None:
    """详设接线表第 1 步：解密件作形参传入，不再解析第二次。"""
    host_app = _load_host()
    cfg = _runtime_config_with_security()

    class _Decryptor:
        @staticmethod
        def decrypt(ciphertext, *, scene="") -> str:
            return f"decrypted:{ciphertext}:{scene}"

    passed = _Decryptor()
    security = host_app.build_outbound_security(cfg, [_endpoint(True)], decryptor=passed)
    assert security.decryptor is passed  # noqa: SLF001
    assert security.decryptor.decrypt("ct", scene="s") == "decrypted:ct:s"  # noqa: SLF001
