"""插件注册表测试。"""

from __future__ import annotations

import pytest

from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.common.registry import Registry


def test_register_normalizes_name_and_get() -> None:
    registry: Registry[str] = Registry("processing stage")
    registry.register("  Dedup ", "impl")

    assert registry.get("dedup") == "impl"
    assert registry.get("DEDUP") == "impl"
    assert registry.names() == ("dedup",)
    assert len(registry) == 1


def test_duplicate_registration_raises_conflict() -> None:
    registry: Registry[str] = Registry("metrics")
    registry.register("latency", "first")

    with pytest.raises(ObserveError) as err:
        registry.register("LATENCY", "second")
    assert err.value.code is ErrorCode.CONFLICT
    assert registry.get("latency") == "first"


@pytest.mark.parametrize("name", ["", "  ", "bad name", "中文", "-lead"])
def test_invalid_name_rejected(name: str) -> None:
    registry: Registry[str] = Registry("evaluators")
    with pytest.raises(ObserveError) as err:
        registry.register(name, "impl")
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_missing_name_reports_not_found_with_available() -> None:
    registry: Registry[str] = Registry("evaluators")
    registry.register("exact_match", "impl")

    with pytest.raises(ObserveError) as err:
        registry.get("missing")
    assert err.value.code is ErrorCode.NOT_FOUND
    assert err.value.detail["available"] == ["exact_match"]
    assert registry.try_get("missing") is None


def test_snapshot_is_read_only() -> None:
    registry: Registry[int] = Registry("metrics")
    registry.register("b", 2)
    registry.register("a", 1)
    snapshot = registry.snapshot()

    assert dict(snapshot) == {"a": 1, "b": 2}
    with pytest.raises(TypeError):
        snapshot["c"] = 3  # type: ignore[index]


def test_unregister_and_contains() -> None:
    registry: Registry[str] = Registry("stages")
    registry.register("clean", "impl")

    assert "clean" in registry
    assert "CLEAN" in registry
    assert "missing" not in registry
    assert "bad name" not in registry
    assert list(registry) == ["clean"]

    assert registry.unregister("clean") == "impl"
    assert "clean" not in registry
    with pytest.raises(ObserveError) as err:
        registry.unregister("clean")
    assert err.value.code is ErrorCode.NOT_FOUND
