# coding: utf-8

"""FEAT-004 远端编排框架中立核心：配置 + 目录 + skills→tools（纯逻辑，裸环境）。"""
from __future__ import annotations

from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig, RemoteEndpoint
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
from agent_runtime.adapters.outbound.remote.tools import card_to_tool


def test_config_endpoint_lookup():
    cfg = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="planner", url="https://a/a2a/", timeout_s=30),
            RemoteEndpoint(agent_id="executor", url="https://b/a2a/"),
        )
    )
    assert cfg.endpoint("planner").url == "https://a/a2a/"
    assert cfg.endpoint("planner").timeout_s == 30
    assert cfg.endpoint("missing") is None
    assert RemoteEndpoint("x", "u").forward_metadata_keys == ()  # 默认不转发 metadata


def test_directory_mark_available_records_skills():
    d = RemoteAgentDirectory()
    d.mark_available("planner", "https://a/a2a/", [{"id": "plan", "description": "规划"}])
    e = d.get("planner")
    assert e is not None and e.available is True
    assert e.skills == [{"id": "plan", "description": "规划"}]
    assert [x.agent_id for x in d.available_entries()] == ["planner"]


def test_directory_unavailable_does_not_impersonate():
    d = RemoteAgentDirectory()
    d.mark_available("planner", "https://a/a2a/", [{"id": "plan"}])
    d.mark_unavailable("planner")
    e = d.get("planner")
    assert e.available is False
    assert e.skills == []  # 降级：清空 skills，不以过期 Card 冒充可用
    assert d.available_entries() == []


def test_card_generates_single_tool_placeholder():
    from agent_runtime.adapters.outbound.remote.directory import RemoteAgentEntry

    entry = RemoteAgentEntry(
        agent_id="planner",
        url="https://a/a2a/",
        skills=[{"id": "plan", "description": "规划任务", "tags": ["core"]}],
    )
    tool = card_to_tool(entry)  # 一个 Card 至多一个工具（§4.1 红线）
    assert tool["name"] == "planner"
    assert "规划任务" in tool["description"]
    assert tool["remote_agent_id"] == "planner"
    assert tool["remote_url"] == "https://a/a2a/"


def test_no_skills_injects_no_tools():
    from agent_runtime.adapters.outbound.remote.directory import RemoteAgentEntry

    # 红线（FEAT-004 §4.1）：远端 Card 无 skills → 不注入任何本地工具
    entry = RemoteAgentEntry(agent_id="bare", url="https://c/a2a/", skills=[])
    assert card_to_tool(entry) is None
