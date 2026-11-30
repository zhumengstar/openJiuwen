"""引擎自带智能分析桥接测试（try_engine_report）。"""

import importlib

from coach import executor


class _FakeEngine:
    """桩：模拟引擎包自带 generate_analysis_suggestions。"""

    def __init__(self, source):
        self._source = source

    def generate_analysis_suggestions(self, metrics):
        if self._source == "llm":
            return {"source": "llm", "model": "demo-model", "analysis": "## 一、总体结论（引擎口径）"}
        return {"source": "fallback", "model": None, "analysis": "## 引擎规则回退文本"}


def _patch_importer(monkeypatch, engine_obj):
    def _fake_import(name, *args, **kwargs):
        if name == "pkg_under_test":
            return engine_obj
        return importlib.import_module(name)

    monkeypatch.setattr(importlib, "import_module", _fake_import)


def test_engine_llm_report_adopted(monkeypatch):
    _patch_importer(monkeypatch, _FakeEngine("llm"))
    result = {"engine_id": "x"}
    executor.try_engine_report(result, "pkg_under_test", {"k": 1})
    report = result.get("engine_report") or {}
    assert report.get("source") == "engine-llm"
    assert report.get("model") == "demo-model"
    assert "总体结论" in (report.get("markdown") or "")


def test_engine_fallback_not_adopted(monkeypatch):
    """引擎未配置 MAAS（自带函数回退文本）→ 不采纳，交由 coach 报告。"""
    _patch_importer(monkeypatch, _FakeEngine("fallback"))
    result = {"engine_id": "x"}
    executor.try_engine_report(result, "pkg_under_test", {"k": 1})
    assert "engine_report" not in result


def test_engine_without_report_fn(monkeypatch):
    _patch_importer(monkeypatch, object())  # 无 generate_analysis_suggestions
    result = {"engine_id": "x"}
    executor.try_engine_report(result, "pkg_under_test", {})
    assert "engine_report" not in result
