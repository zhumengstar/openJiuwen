# coding: utf-8

"""DFX-001 批一：配置段与条件装配的判据。

锁定三条：
1. OtelConfig 默认关闭——未显式 enabled=true 时 `maybe_assemble` 恒为 None（零装配零开销）；
2. OTEL_* 环境变量回退的优先级——配置树 > OTEL_* > 内置默认（哨兵字段才走回退）；
3. 非法值（协议/headers/超时/采样率）在装配期抛错而非静默退回。
"""
from __future__ import annotations

import pytest

from agent_runtime.bootstrap.config.runtime_config import OtelConfig, RuntimeConfig
from agent_runtime.bootstrap.trajectory import _resolve, maybe_assemble


def test_default_disabled_produces_no_assembly() -> None:
    assert maybe_assemble(None) is None
    assert maybe_assemble(RuntimeConfig()) is None
    assert maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=False))) is None


def test_enabled_but_unsupported_env_only_warns(monkeypatch, caplog) -> None:
    """设置了不支持的 OTEL_* 变量时启动 WARN 指出替代项（不静默失效）。

    「不静默失效」是两半：WARN 出现 **且装配照常产出**——只断言日志
    不测返回值时，装配被静默关掉这个测试照样绿（评审二轮实证）。
    """
    monkeypatch.setenv("OTEL_SDK_DISABLED", "true")
    with caplog.at_level("WARNING"):
        assembly = maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True)))
    assert any("OTEL_SDK_DISABLED" in r.getMessage() for r in caplog.records)
    assert assembly is not None, "不支持的 env 只应 WARN——装配被静默关闭就是失效"


def test_config_tree_wins_over_env(monkeypatch) -> None:
    # 测试桩 mock 端点（env/yaml 为测试专用主机名），非生产配置
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://env:4317")  # NOSONAR(S5332)
    monkeypatch.setenv("OTEL_SERVICE_NAME", "env-name")
    resolved = _resolve(
        OtelConfig(enabled=True, endpoint="http://yaml:4317", service_name="yaml-name")  # NOSONAR(S5332)
    )
    assert resolved["endpoint"] == "http://yaml:4317"  # NOSONAR(S5332)
    assert resolved["service_name"] == "yaml-name"


def test_env_fills_sentinel_fields(monkeypatch) -> None:
    """哨兵字段（空串/0/-1）才走 OTEL_* 回退——否则环境变量对 dataclass 默认永不生效。"""
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://env:4317")  # NOSONAR(S5332)
    monkeypatch.setenv("OTEL_SERVICE_NAME", "env-name")
    # OTEL_EXPORTER_OTLP_TIMEOUT 按 OTel 规范是毫秒（本仓 Java 侧同口径），读回转秒
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_TIMEOUT", "5000")
    monkeypatch.setenv("OTEL_TRACES_SAMPLER_ARG", "0.5")
    resolved = _resolve(OtelConfig(enabled=True))
    assert resolved["endpoint"] == "http://env:4317"  # NOSONAR(S5332)
    assert resolved["service_name"] == "env-name"
    assert resolved["timeout_s"] == 5.0
    assert resolved["sample_rate"] == 0.5


def test_builtin_default_after_env_absent(monkeypatch) -> None:
    monkeypatch.delenv("OTEL_SERVICE_NAME", raising=False)
    resolved = _resolve(OtelConfig(enabled=True))
    assert resolved["service_name"] == "agent-runtime"
    assert resolved["timeout_s"] == 10.0
    assert resolved["sample_rate"] == 1.0
    assert resolved["endpoint"] == "http://localhost:4317"


def test_headers_parsed_from_env(monkeypatch) -> None:
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_HEADERS", "Authorization=Bearer t1, x-a = b")
    resolved = _resolve(OtelConfig(enabled=True))
    assert resolved["headers"] == {"Authorization": "Bearer t1", "x-a": "b"}


def test_unsupported_exporter_var_warns_with_hint(monkeypatch, caplog) -> None:
    """DEFECT-DFX-D2：OTEL_TRACES_EXPORTER=jaeger 曾落静默黑洞——不在枚举表、
    不被读取、零告警，与模块「不静默失效」承诺直接矛盾。
    """
    monkeypatch.setenv("OTEL_TRACES_EXPORTER", "jaeger")
    with caplog.at_level("WARNING"):
        assembly = maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True)))
    hits = [m for m in (r.getMessage() for r in caplog.records) if "OTEL_TRACES_EXPORTER" in m]
    assert hits and "OTEL_EXPORTER_OTLP_ENDPOINT" in hits[0], "WARN 须指出替代项"
    assert assembly is not None, "不支持的 env 只应 WARN——装配被静默关闭就是失效"


def test_unknown_otel_var_also_warns(monkeypatch, caplog) -> None:
    """反向检测覆盖表外变量：未枚举的 OTEL_* 同样 WARN（通用提示）——
    枚举式实现的告警面永远追不上 OTel 生态的变量数（D2 的根因）。
    """
    monkeypatch.setenv("OTEL_SPAN_PROCESSOR", "simple")
    with caplog.at_level("WARNING"):
        maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True)))
    assert any("OTEL_SPAN_PROCESSOR" in r.getMessage() for r in caplog.records)


def test_supported_env_vars_do_not_warn(monkeypatch, caplog) -> None:
    """支持集内的变量不得误报。OTEL_RESOURCE_ATTRIBUTES 由 provider 真实消费
    （service.instance.id 三级取值）——对它误报「不支持」比静默更糟（指错路）。
    """
    monkeypatch.setenv("OTEL_RESOURCE_ATTRIBUTES", "service.instance.id=inst-1")
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "https://env:4318")
    with caplog.at_level("WARNING"):
        maybe_assemble(RuntimeConfig(otel=OtelConfig(enabled=True)))
    for record in caplog.records:
        message = record.getMessage()
        assert "OTEL_RESOURCE_ATTRIBUTES" not in message
        assert "OTEL_EXPORTER_OTLP_ENDPOINT" not in message


def test_otel_env_support_set_matches_code() -> None:
    """OTEL_* 支持/不支持集合 == 全仓真实读取面（方案 B 的防漂移锁）。

    `_warn_unsupported_env` 的正确性完全押在这两个集合上：漏列一个真实
    生效的变量（OTEL_RESOURCE_ATTRIBUTES 由 provider 而非 _resolve 读取，
    曾差点因此漏列），告警就从「提示」变成「指错路」。新增 OTEL_* 读取点
    必须同步集合，否则本测试即红。
    """
    import re
    from pathlib import Path

    from agent_runtime.bootstrap import trajectory as traj_mod

    root = Path(__file__).resolve().parents[1]
    found = set()
    for py in root.rglob("*.py"):
        if "tests" in py.parts or "__pycache__" in py.parts:
            continue
        found.update(re.findall(r'"(OTEL_[A-Z_]+)"', py.read_text(encoding="utf-8")))
    supported = getattr(traj_mod, "_SUPPORTED_ENV")  # noqa: B009  ——门禁 G.CLS.11 规定形态（禁直接读私有成员）
    unsupported = getattr(traj_mod, "_UNSUPPORTED_ENV")  # noqa: B009  ——同上
    declared = set(supported) | set(unsupported)
    assert found == declared, (
        f"OTEL_* 读取面漂移——代码里有但未声明：{sorted(found - declared)}；"
        f"声明了但代码里无读取点：{sorted(declared - found)}"
    )


def test_yaml_headers_replace_env(monkeypatch) -> None:
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_HEADERS", "a=1")
    resolved = _resolve(OtelConfig(enabled=True, headers={"b": "2"}))
    assert resolved["headers"] == {"b": "2"}


def test_illegal_protocol_fails() -> None:
    with pytest.raises(ValueError, match="非法 OTLP 协议"):
        _resolve(OtelConfig(enabled=True, protocol="thrift"))


def test_illegal_headers_fails(monkeypatch) -> None:
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_HEADERS", "no-equals-sign")
    with pytest.raises(ValueError, match="非法段"):
        _resolve(OtelConfig(enabled=True))


def test_illegal_timeout_fails(monkeypatch) -> None:
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_TIMEOUT", "abc")
    with pytest.raises(ValueError, match="非法值"):
        _resolve(OtelConfig(enabled=True))


def test_timeout_env_is_milliseconds_per_otel_spec(monkeypatch) -> None:
    """OTEL_EXPORTER_OTLP_TIMEOUT 按 OTel 规范是毫秒，读回 ÷1000 转秒——
    500 毫秒 = 0.5 秒；按秒解析会把 5000 读成 5000 秒（评审实证）。
    """
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_TIMEOUT", "500")
    resolved = _resolve(OtelConfig(enabled=True))
    assert resolved["timeout_s"] == 0.5


def test_illegal_sample_rate_fails(monkeypatch) -> None:
    monkeypatch.setenv("OTEL_TRACES_SAMPLER_ARG", "abc")
    with pytest.raises(ValueError, match="非法值"):
        _resolve(OtelConfig(enabled=True))


def test_sample_rate_zero_is_legitimate() -> None:
    """0.0 是合法值（全不采）——不能用 0 当哨兵。"""
    resolved = _resolve(OtelConfig(enabled=True, sample_rate=0.0))
    assert resolved["sample_rate"] == 0.0
