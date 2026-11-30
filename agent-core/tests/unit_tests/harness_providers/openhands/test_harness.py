# coding: utf-8
# Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.

"""Unit tests for the OpenHands Software Agent SDK ``HarnessProtocol`` adapter."""

from __future__ import annotations

import asyncio
import importlib.util
import sys
import threading
import time
from dataclasses import dataclass, field
from types import ModuleType, SimpleNamespace
from typing import Callable

import pytest

from openjiuwen.harness_protocol import (
    DeliveryMode,
    HarnessCapability,
    HarnessContext,
    HarnessError,
    HarnessEvent,
    HarnessInput,
    HarnessProtocol,
    HarnessProvider,
    HarnessState,
    ItemEventKind,
    ItemLifecycleEvent,
    McpServerConfig,
    McpTransport,
    ModelChoice,
    ModelEndpoint,
    OutputChannel,
    OutputEvent,
    ResumePolicy,
    TurnEventKind,
    TurnLifecycleEvent,
    TurnStatus,
    UsageUpdatedEvent,
)
from openjiuwen.harness_providers.openhands import (
    OpenHandsHarness,
    OpenHandsHarnessConfig,
    OpenHandsHarnessProvider,
)


@dataclass
class _FakeRunScript:
    events: tuple[object, ...] = ()
    status: str = "finished"
    error: BaseException | None = None
    wait_until_paused: bool = False
    paused_event: threading.Event = field(default_factory=threading.Event)


@dataclass
class _FakeSdkState:
    scripts: list[_FakeRunScript]
    llm_kwargs: list[dict[str, object]] = field(default_factory=list)
    agent_kwargs: list[dict[str, object]] = field(default_factory=list)
    conv_kwargs: list[dict[str, object]] = field(default_factory=list)
    prompts: list[str] = field(default_factory=list)
    close_count: int = 0


def _install_fake_sdk(monkeypatch: pytest.MonkeyPatch, *scripts: _FakeRunScript) -> _FakeSdkState:
    state = _FakeSdkState(scripts=list(scripts))
    module = ModuleType("openhands.sdk")
    parent_pkg = ModuleType("openhands")
    parent_pkg.sdk = module  # type: ignore[attr-defined]

    class FakeLLM:
        def __init__(self, **kwargs: object) -> None:
            state.llm_kwargs.append(dict(kwargs))

    class FakeTool:
        def __init__(self, name: str) -> None:
            self.name = name

    class FakeAgentContext:
        def __init__(self, **kwargs: object) -> None:
            self.kwargs = kwargs

    class FakeAgent:
        def __init__(self, **kwargs: object) -> None:
            state.agent_kwargs.append(dict(kwargs))

    class FakeConversation:
        def __init__(self, **kwargs: object) -> None:
            state.conv_kwargs.append(dict(kwargs))
            self._callbacks: list[Callable[[object], None]] = list(kwargs.get("callbacks") or [])  # type: ignore[arg-type]
            self.state = SimpleNamespace(execution_status=SimpleNamespace(value="idle"))
            self._pending_prompt: str | None = None

        def send_message(self, prompt: str) -> None:
            state.prompts.append(prompt)
            self._pending_prompt = prompt

        def run(self) -> None:
            idx = len(state.prompts) - 1
            script = state.scripts[idx]
            for ev in script.events:
                for cb in self._callbacks:
                    cb(ev)
            if script.wait_until_paused:
                script.paused_event.wait(timeout=5)
            if script.error is not None:
                raise script.error
            self.state.execution_status = SimpleNamespace(value=script.status)

        def pause(self) -> None:
            for script in state.scripts:
                script.paused_event.set()
            self.state.execution_status = SimpleNamespace(value="paused")

        def close(self) -> None:
            state.close_count += 1
            for script in state.scripts:
                script.paused_event.set()

    class FakeACPAgent:
        def __init__(self, **kwargs: object) -> None:
            state.agent_kwargs.append({"_kind": "ACPAgent", **kwargs})

    module.LLM = FakeLLM  # type: ignore[attr-defined]
    module.Tool = FakeTool  # type: ignore[attr-defined]
    module.AgentContext = FakeAgentContext  # type: ignore[attr-defined]
    module.Agent = FakeAgent  # type: ignore[attr-defined]
    module.ACPAgent = FakeACPAgent  # type: ignore[attr-defined]
    module.Conversation = FakeConversation  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "openhands", parent_pkg)
    monkeypatch.setitem(sys.modules, "openhands.sdk", module)
    return state


def _make_message_event(event_id: str, role: str, text: str, thinking: str = "") -> object:
    class MessageEvent:
        pass

    class TextContent:
        def __init__(self, t: str) -> None:
            self.text = t

    class ThinkingBlock:
        def __init__(self, t: str) -> None:
            self.thinking = t

    blocks: list[object] = []
    if thinking:
        blocks.append(ThinkingBlock(thinking))
    if text:
        blocks.append(TextContent(text))

    ev = MessageEvent()
    ev.id = event_id  # type: ignore[attr-defined]
    ev.source = role  # type: ignore[attr-defined]
    ev.llm_message = SimpleNamespace(role=role, content=blocks)  # type: ignore[attr-defined]
    return ev


def _make_action_event(call_id: str, tool_name: str) -> object:
    class ActionEvent:
        pass

    ev = ActionEvent()
    ev.id = f"act-{call_id}"  # type: ignore[attr-defined]
    ev.tool_call_id = call_id  # type: ignore[attr-defined]
    ev.tool_name = tool_name  # type: ignore[attr-defined]
    ev.action = SimpleNamespace(command="pytest")  # type: ignore[attr-defined]
    return ev


def _make_observation_event(call_id: str, tool_name: str) -> object:
    class ObservationEvent:
        pass

    ev = ObservationEvent()
    ev.id = f"obs-{call_id}"  # type: ignore[attr-defined]
    ev.tool_call_id = call_id  # type: ignore[attr-defined]
    ev.tool_name = tool_name  # type: ignore[attr-defined]
    return ev


async def _wait_idle(harness: HarnessProtocol) -> None:
    deadline = time.monotonic() + 2
    while harness.state is not HarnessState.IDLE:
        assert time.monotonic() < deadline
        await asyncio.sleep(0.01)


def test_provider_card_and_model_config_mapping() -> None:
    provider = OpenHandsHarnessProvider()
    assert isinstance(provider, HarnessProvider)
    assert provider.card.name == "openhands"
    assert provider.card.supports(HarnessCapability.ENDPOINT_MODELS)
    assert provider.card.supports(HarnessCapability.MCP_TOOLS)

    mapped = provider.model_config(
        ModelChoice(
            model="claude-sonnet-4",
            effort="high",
            endpoint=ModelEndpoint(api_base="https://llm.local", api_key="secret", provider="openai"),
        ),
    )
    assert mapped == {
        "model": "claude-sonnet-4",
        "reasoning_effort": "high",
        "base_url": "https://llm.local",
        "api_key": "secret",
    }
    with pytest.raises(ValueError, match="no authentication fallback"):
        provider.model_config(ModelChoice(model="m"), fallback=ModelChoice(model="n"))

    # If full agent-core core dependencies are installed, also verify factory registration.
    if importlib.util.find_spec("pysbd") is not None:
        from openjiuwen.harness_providers import PROVIDER_NAMES, resolve_provider

        assert "openhands" in PROVIDER_NAMES
        assert isinstance(resolve_provider("openhands"), OpenHandsHarnessProvider)


def test_turn_error_and_interrupt_and_acp_mode(monkeypatch: pytest.MonkeyPatch, tmp_path) -> None:
    class AgentErrorEvent:
        id = "err-1"
        tool_call_id = "tc-err"
        tool_name = "TerminalTool"
        error = "command exit 1"

    fake_state = _install_fake_sdk(
        monkeypatch,
        _FakeRunScript(events=(AgentErrorEvent(),), status="error"),
        _FakeRunScript(status="paused"),
    )

    async def scenario() -> tuple[TurnLifecycleEvent, TurnLifecycleEvent]:
        harness = OpenHandsHarnessProvider.create(
            {
                "model": "gpt-5.6",
                "cwd": str(tmp_path),
                "acp_command": ["openhands-acp", "--stdio"],
            }
        )
        await harness.start(
            HarnessContext(
                agent_name="acp-coder",
                agent_id="acp-1",
                host_session_id="host-acp",
                system_prompt="",
                cwd=str(tmp_path),
            )
        )
        r1 = await harness.send(HarnessInput(content="turn1"))
        turn1_events = [ev async for ev in harness.turn_events(r1.turn_id)]
        r2 = await harness.send(HarnessInput(content="turn2"))
        turn2_events = [ev async for ev in harness.turn_events(r2.turn_id)]
        await _wait_idle(harness)
        await harness.stop()
        terminal_kinds = {TurnEventKind.FINISHED, TurnEventKind.ABORTED, TurnEventKind.FAILED}
        t1_final = [
            e.event
            for e in turn1_events
            if isinstance(e.event, TurnLifecycleEvent) and e.event.kind in terminal_kinds
        ][-1]
        t2_final = [
            e.event
            for e in turn2_events
            if isinstance(e.event, TurnLifecycleEvent) and e.event.kind in terminal_kinds
        ][-1]
        return t1_final, t2_final

    t1, t2 = asyncio.run(scenario())
    assert fake_state.agent_kwargs[0]["_kind"] == "ACPAgent"
    assert t1.kind is TurnEventKind.FAILED and t1.result is not None
    assert t1.result.status is TurnStatus.FAILED and t1.result.error is not None
    assert "command exit 1" in t1.result.error.message
    assert t2.kind is TurnEventKind.ABORTED and t2.result is not None
    assert t2.result.status is TurnStatus.INTERRUPTED


def test_config_validation() -> None:
    with pytest.raises(ValueError, match="non-empty"):
        OpenHandsHarnessConfig(model=" ")
    with pytest.raises(ValueError, match="unknown OpenHands configuration"):
        OpenHandsHarnessConfig.from_mapping({"bad_field": 1})


def test_turn_execution_translates_events_mcp_and_skills(monkeypatch: pytest.MonkeyPatch, tmp_path) -> None:
    skill_dir = tmp_path / "skill-src"
    skill_dir.mkdir()
    (skill_dir / "SKILL.md").write_text("---\nname: demo-skill\ndescription: demo\n---\nhi\n", encoding="utf-8")

    class LLMCompletionLogEvent:
        id = "log-1"
        prompt_tokens = 120
        completion_tokens = 30

    fake_state = _install_fake_sdk(
        monkeypatch,
        _FakeRunScript(
            events=(
                _make_action_event("tc-1", "TerminalTool"),
                _make_observation_event("tc-1", "TerminalTool"),
                _make_message_event("msg-1", "assistant", "Fixed bug.", thinking="Plan fix."),
                LLMCompletionLogEvent(),
            ),
            status="finished",
        ),
    )

    async def scenario() -> list[HarnessEvent]:
        harness = OpenHandsHarness(
            OpenHandsHarnessConfig(
                model="gpt-5.6",
                cwd=str(tmp_path),
                tools=("TerminalTool",),
                skills=({"dir": str(skill_dir)},),  # type: ignore[arg-type]
            )
        )
        ctx = HarnessContext(
            agent_name="coder",
            agent_id="coder-1",
            host_session_id="host-1",
            system_prompt="Be careful.",
            cwd=str(tmp_path),
            env={"LLM_API_KEY": "env-fallback-key"},
            mcp_servers=(
                McpServerConfig(
                    name="fs",
                    transport=McpTransport.STDIO,
                    command=("mcp-fs", "--root", str(tmp_path)),
                ),
            ),
        )
        await harness.start(ctx)
        receipt = await harness.send(HarnessInput(content="Run tests"))
        assert receipt.turn_id
        assert receipt.accepted_mode is DeliveryMode.AUTO
        turn_events = [ev async for ev in harness.turn_events(receipt.turn_id)]
        await _wait_idle(harness)
        await harness.stop()
        return turn_events

    events = asyncio.run(scenario())
    assert fake_state.prompts == ["Run tests"]
    assert fake_state.close_count == 1
    assert fake_state.llm_kwargs[0]["api_key"] == "env-fallback-key"
    assert "mcpServers" in fake_state.agent_kwargs[0]["mcp_config"]  # type: ignore[operator]
    assert (tmp_path / ".openhands" / "skills" / "demo-skill" / "SKILL.md").is_file()

    payloads = [e.event for e in events]
    assert any(isinstance(p, ItemLifecycleEvent) and p.kind is ItemEventKind.STARTED for p in payloads)
    assert any(isinstance(p, ItemLifecycleEvent) and p.kind is ItemEventKind.COMPLETED for p in payloads)
    assert any(isinstance(p, OutputEvent) and p.channel is OutputChannel.REASONING for p in payloads)
    assert any(isinstance(p, UsageUpdatedEvent) and p.usage.total_tokens == 150 for p in payloads)
    assert any(
        isinstance(p, OutputEvent) and p.channel is OutputChannel.ANSWER and p.content == "Fixed bug."
        for p in payloads
    )
    finished = [p for p in payloads if isinstance(p, TurnLifecycleEvent) and p.kind is TurnEventKind.FINISHED][-1]
    assert finished.result is not None and finished.result.final_output == "Fixed bug."
    assert finished.result.usage is not None and finished.result.usage.total_tokens == 150


def test_missing_sdk_raises_clean_harness_error(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setitem(sys.modules, "openhands.sdk", None)  # type: ignore[arg-type]

    async def scenario() -> None:
        harness = OpenHandsHarness()
        with pytest.raises(HarnessError, match="openhands-sdk is required"):
            await harness.start(
                HarnessContext(
                    agent_name="coder",
                    agent_id="coder-1",
                    host_session_id="host-1",
                    system_prompt="",
                    resume_policy=ResumePolicy.NEW,
                )
            )

    asyncio.run(scenario())


@pytest.mark.skipif(
    importlib.util.find_spec("openhands.sdk") is None,
    reason="openhands-sdk is not installed in this environment",
)
def test_real_openhands_sdk_session_open_and_close(tmp_path) -> None:
    """Smoke-test real OpenHands SDK LLM + Agent + LocalConversation initialization without network."""

    async def scenario() -> None:
        harness = OpenHandsHarness(
            OpenHandsHarnessConfig(
                model="gpt-5.6",
                api_key="dummy-offline-key",
                cwd=str(tmp_path),
            )
        )
        await harness.start(
            HarnessContext(
                agent_name="oh-real",
                agent_id="oh-real-1",
                host_session_id="host-real",
                system_prompt="Offline smoke verification.",
                cwd=str(tmp_path),
            )
        )
        assert harness.state is HarnessState.IDLE
        assert harness.provider_session_id is not None
        assert harness.provider_session_id.startswith("openhands-")
        await harness.stop()
        assert harness.state is HarnessState.TERMINATED

    asyncio.run(scenario())
