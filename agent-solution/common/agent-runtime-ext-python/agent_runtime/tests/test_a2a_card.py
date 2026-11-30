# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name


"""FEAT-001 Card 的技能项：经组合根到达对外卡片，不配时不声明（venv，a2a-sdk）。

卡片的名称、版本、能力位默认值与模态默认值的判据在 `test_a2a_app.py`、
`test_a2a_access_config.py`、`test_a2a_wire_facts.py`，都走组合根出卡片。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a")


def test_composition_root_defaults_to_no_skills():
    """不配技能时卡片不声明技能——权威 :51 的反面：无技能的卡片不应被误认为可调用工具集合。"""
    from agent_runtime.adapters.inbound.a2a.card import build_agent_card

    card = build_agent_card(name="agent", description="", version="1.0.0", url="u")
    assert len(card.skills) == 0
