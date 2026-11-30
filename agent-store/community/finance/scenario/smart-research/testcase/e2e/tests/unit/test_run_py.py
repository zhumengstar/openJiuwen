# -*- coding: utf-8 -*-
"""run.py 纯逻辑单元测试：_topo_sort / check_dependencies。"""
import sys
from pathlib import Path

import pytest

_E2E_ROOT = str(Path(__file__).resolve().parents[2])
if _E2E_ROOT not in sys.path:
    sys.path.append(_E2E_ROOT)

import run as run_mod
from run import _topo_sort


@pytest.fixture
def fake_graph(monkeypatch):
    """构造确定的依赖图：1<-0 表示 0 依赖 1。TESTS 仅提供标签字段。"""
    monkeypatch.setattr(run_mod, "DEPENDS", {0: [1], 2: [1, 0], 3: []})
    monkeypatch.setattr(
        run_mod, "TESTS", [("T0", "x", "描述0"), ("T1", "x", "描述1"), ("T2", "x", "描述2"), ("T3", "x", "描述3")]
    )


class TestTopoSort:
    @staticmethod
    def test_no_deps_keeps_sorted_order(fake_graph):
        assert _topo_sort({3, 1}) == [1, 3]

    @staticmethod
    def test_dependency_comes_before_dependent(fake_graph):
        assert _topo_sort({0, 1}) == [1, 0]

    @staticmethod
    def test_transitive_dependencies(fake_graph):
        assert _topo_sort({2, 1, 0}) == [1, 0, 2]

    @staticmethod
    def test_dep_outside_selection_is_ignored(fake_graph):
        assert _topo_sort({0}) == [0]

    @staticmethod
    def test_duplicates_collapsed(fake_graph):
        assert sorted(_topo_sort({1, 1, 3})) == [1, 3]


class TestCheckDependencies:
    @staticmethod
    def test_complete_selection_returns_topo_order_no_prompt(fake_graph, monkeypatch):
        def fail_input(*a, **k):
            raise AssertionError("不应触发补选交互")

        monkeypatch.setattr("builtins.input", fail_input)
        assert run_mod.check_dependencies([0, 1]) == [1, 0]

    @staticmethod
    def test_missing_deps_auto_added_on_yes(fake_graph, monkeypatch, capsys):
        monkeypatch.setattr("builtins.input", lambda *a, **k: "Y")
        ordered = run_mod.check_dependencies([2])
        assert ordered == [1, 0, 2]
        assert "已补选" in capsys.readouterr().out

    @staticmethod
    def test_missing_deps_kept_missing_on_no(fake_graph, monkeypatch, capsys):
        monkeypatch.setattr("builtins.input", lambda *a, **k: "n")
        ordered = run_mod.check_dependencies([2])
        assert ordered == [2]
        assert "需要补选" in capsys.readouterr().out

    @staticmethod
    def test_transitive_missing_collected(fake_graph, monkeypatch, capsys):
        monkeypatch.setattr(run_mod, "DEPENDS", {5: [4], 4: [3]})
        monkeypatch.setattr(
            run_mod,
            "TESTS",
            [("A", "x", "d"), ("B", "x", "d"), ("C", "x", "d"), ("D", "x", "d"), ("E", "x", "d"), ("F", "x", "d")],
        )
        monkeypatch.setattr("builtins.input", lambda *a, **k: "Y")
        ordered = run_mod.check_dependencies([5])
        assert ordered == [3, 4, 5]
