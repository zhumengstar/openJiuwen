# coding: utf-8

"""FEAT-004 远端 Card 拉取（venv：fake httpx 验提取 + 真拉取我方 a2a card 端点）。

卡片描述记进目录的判据走生产装配入口（`test_remote_delegation_rail_real_framework.py`）。
"""
from __future__ import annotations

import asyncio

import pytest

pytest.importorskip("a2a")

from agent_runtime.adapters.outbound.remote.card_resolver import RemoteCardResolver  # noqa: E402


def _run(coro):
    return asyncio.run(coro)


class _FakeResp:
    def __init__(self, status_code, data):
        self.status_code = status_code
        self._data = data

    def json(self):
        return self._data


class _FakeHttpx:
    """按 path 后缀返回预置响应；未命中的 path → 404。unreachable=True → get 抛错。"""

    def __init__(self, card=None, unreachable=False):
        self._card = card
        self._unreachable = unreachable

    async def get(self, url):
        if self._unreachable:
            raise ConnectionError("unreachable")
        if url.endswith("/.well-known/agent-card.json") and self._card is not None:
            return _FakeResp(200, self._card)
        return _FakeResp(404, {})


_CARD = {
    "name": "PlannerAgent",
    "skills": [
        {"id": "plan", "name": "规划", "description": "拆解任务", "tags": ["core"]},
        {"id": "estimate", "name": "估时", "description": "估算工时"},
    ],
}


def test_fetch_extracts_skills():
    resolver = RemoteCardResolver(_FakeHttpx(card=_CARD))
    card = _run(resolver.fetch("https://planner/a2a/"))
    assert card is not None
    assert card["name"] == "PlannerAgent"
    assert [s["id"] for s in card["skills"]] == ["plan", "estimate"]


def test_fetch_unreachable_returns_none():
    resolver = RemoteCardResolver(_FakeHttpx(unreachable=True))
    assert _run(resolver.fetch("https://down/a2a/")) is None
