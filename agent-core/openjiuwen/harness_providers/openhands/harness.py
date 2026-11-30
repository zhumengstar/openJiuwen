# coding: utf-8
# Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.

"""HarnessProtocol v1 implementation backed by the OpenHands Software Agent SDK."""

from __future__ import annotations

import asyncio
import importlib
import json
import uuid
from typing import Any

from openjiuwen.harness_protocol import (
    PROTOCOL_VERSION,
    AbortMode,
    HarnessCapability,
    HarnessCard,
    HarnessContext,
    HarnessError,
    HarnessInput,
    HarnessProtocolError,
    HostCapability,
    McpServerConfig,
    McpTransport,
    ResumePolicy,
    TurnEventKind,
    TurnResult,
    UnsupportedHarnessCapabilityError,
    json_value_to_builtin,
)
from openjiuwen.harness_providers.base import PendingTurn, SerializedTurnHarness, TurnTiming, logger
from openjiuwen.harness_providers.openhands.config import OpenHandsHarnessConfig
from openjiuwen.harness_providers.openhands.mapping import MappedOpenHandsEvent, OpenHandsTurnAccumulator
from openjiuwen.harness_providers.skills import install_skills

ADAPTER_VERSION = "0.1.0"


class OpenHandsHarness(SerializedTurnHarness):
    """Adapt one reusable OpenHands ``Conversation`` session to protocol v1."""

    card = HarnessCard(
        name="openhands",
        implementation_version=ADAPTER_VERSION,
        protocol_version=PROTOCOL_VERSION,
        compatible_protocol_versions=frozenset({PROTOCOL_VERSION}),
        capabilities=frozenset({HarnessCapability.MCP_TOOLS, HarnessCapability.ENDPOINT_MODELS}),
        optional_host_capabilities=frozenset({HostCapability.MCP_SERVERS}),
    )

    def __init__(self, config: OpenHandsHarnessConfig | None = None) -> None:
        self._config = config or OpenHandsHarnessConfig()
        super().__init__(event_buffer_capacity=self._config.event_buffer_capacity)
        self._conversation: Any = None
        self._active_callback: Any = None

    def _validate_context(self, context: HarnessContext) -> None:
        super()._validate_context(context)
        if context.resume_policy is ResumePolicy.REQUIRE_RESUME or context.checkpoint is not None:
            raise UnsupportedHarnessCapabilityError("the OpenHands adapter does not restore protocol checkpoints")

    async def _open_session(self, context: HarnessContext) -> str | None:
        workspace_dir = context.cwd or self._config.cwd or "workspace/project"
        await asyncio.to_thread(
            install_skills,
            self._config.skills,
            provider="openhands",
            cwd=workspace_dir,
            conflict=self._config.skill_conflict,
        )
        sdk = _load_openhands_sdk()
        session_id = f"openhands-{uuid.uuid4().hex}"
        mcp_config = _translate_mcp_servers(context.mcp_servers)

        def on_event(event: object) -> None:
            cb = self._active_callback
            if cb is not None:
                cb(event)

        conversation: Any = None
        try:
            llm = _build_llm(sdk, self._config, context)
            agent = _build_agent(
                sdk,
                self._config,
                llm=llm,
                mcp_config=mcp_config,
                system_prompt=context.system_prompt,
            )

            conv_kwargs: dict[str, Any] = {
                "agent": agent,
                "workspace": workspace_dir,
                "callbacks": [on_event],
                "max_iteration_per_run": self._config.max_iteration_per_run,
                "stuck_detection": self._config.stuck_detection,
                "delete_on_close": self._config.delete_on_close,
            }
            if self._config.max_budget_per_run is not None:
                conv_kwargs["max_budget_per_run"] = self._config.max_budget_per_run
            if self._config.persistence_dir is not None:
                conv_kwargs["persistence_dir"] = self._config.persistence_dir

            conversation = await asyncio.to_thread(sdk.Conversation, **conv_kwargs)
        except Exception:
            if conversation is not None:
                await _close_conversation_quietly(conversation)
            raise HarnessError("failed to start the OpenHands SDK runtime") from None

        self._conversation = conversation
        return session_id

    async def _close_session(self) -> None:
        conversation = self._conversation
        self._conversation = None
        self._active_callback = None
        if conversation is not None:
            await _close_conversation_quietly(conversation)

    async def _interrupt_turn(self, turn: PendingTurn, mode: AbortMode) -> None:
        _ = turn, mode
        conversation = self._conversation
        if conversation is not None and hasattr(conversation, "pause"):
            await asyncio.to_thread(conversation.pause)

    async def _execute_turn(self, turn: PendingTurn) -> tuple[TurnEventKind, TurnResult]:
        timing = TurnTiming()
        conversation = self._conversation
        session_id = self._session_id
        if conversation is None or session_id is None:
            raise HarnessProtocolError("OpenHands session disappeared during an active cycle")
        accumulator = OpenHandsTurnAccumulator(turn_id=turn.turn_id, root_session_id=session_id)
        loop = asyncio.get_running_loop()

        def handle_sync_event(sdk_event: object) -> None:
            future = asyncio.run_coroutine_threadsafe(
                self._handle_sdk_event(turn, accumulator, sdk_event),
                loop,
            )
            future.result()

        self._active_callback = handle_sync_event
        prompt_text = _to_openhands_prompt(turn.content)
        try:
            execution_status = await asyncio.to_thread(_run_conversation, conversation, prompt_text)
        except Exception as exc:
            if turn.stop_requested:
                return TurnEventKind.ABORTED, accumulator.build_stopped_result(
                    started_at=timing.started_at,
                    started_monotonic=timing.started_monotonic,
                )
            return TurnEventKind.FAILED, accumulator.build_failed_result(
                exc,
                started_at=timing.started_at,
                started_monotonic=timing.started_monotonic,
            )
        finally:
            self._active_callback = None

        if turn.stop_requested and execution_status not in {"paused", "stuck"}:
            return TurnEventKind.ABORTED, accumulator.build_stopped_result(
                started_at=timing.started_at,
                started_monotonic=timing.started_monotonic,
            )

        return accumulator.build_terminal_result(
            execution_status,
            started_at=timing.started_at,
            started_monotonic=timing.started_monotonic,
        )

    async def _handle_sdk_event(
        self,
        turn: PendingTurn,
        accumulator: OpenHandsTurnAccumulator,
        sdk_event: object,
    ) -> None:
        for mapped in accumulator.consume(sdk_event):
            await self._emit_mapped(turn, mapped)

    async def _emit_mapped(self, turn: PendingTurn, mapped: MappedOpenHandsEvent) -> None:
        await self._emit(
            mapped.payload,
            turn=turn,
            item_id=mapped.item_id,
            provider_session_id=self._session_id,
        )


def _build_llm(sdk: Any, config: OpenHandsHarnessConfig, context: HarnessContext) -> Any:
    """Construct an OpenHands ``LLM`` instance with env API-key fallback."""
    api_key = config.api_key or context.env.get("LLM_API_KEY") or config.env.get("LLM_API_KEY")
    llm_kwargs: dict[str, Any] = {"model": config.model}
    if api_key is not None:
        llm_kwargs["api_key"] = api_key
    if config.base_url is not None:
        llm_kwargs["base_url"] = config.base_url
    if config.reasoning_effort is not None:
        llm_kwargs["reasoning_effort"] = config.reasoning_effort
    if config.max_output_tokens is not None:
        llm_kwargs["max_output_tokens"] = config.max_output_tokens
    return sdk.LLM(**llm_kwargs)


def _build_agent(
    sdk: Any,
    config: OpenHandsHarnessConfig,
    *,
    llm: Any,
    mcp_config: dict[str, Any],
    system_prompt: str,
) -> Any:
    """Build either a native OpenHands ``Agent`` or an ``ACPAgent`` wrapper."""
    agent_tools = [sdk.Tool(name=name) for name in config.tools]
    agent_ctx = sdk.AgentContext(system_message_suffix=system_prompt) if system_prompt else None
    common_kwargs: dict[str, Any] = {
        "llm": llm,
        "tools": agent_tools,
        "mcp_config": mcp_config,
        "agent_context": agent_ctx,
    }
    if config.acp_command is not None:
        acp_cls = getattr(sdk, "ACPAgent", None) or importlib.import_module("openhands.sdk.agent.acp_agent").ACPAgent
        return acp_cls(**common_kwargs, acp_command=list(config.acp_command))
    return sdk.Agent(**common_kwargs)


def _run_conversation(conversation: Any, prompt_text: str) -> str | None:
    conversation.send_message(prompt_text)
    conversation.run()
    state = getattr(conversation, "state", None)
    status = getattr(state, "execution_status", None)
    return getattr(status, "value", str(status)) if status is not None else "finished"


def _translate_mcp_servers(servers: tuple[McpServerConfig, ...]) -> dict[str, Any]:
    mcp_servers: dict[str, dict[str, Any]] = {}
    for server in servers:
        if server.transport is McpTransport.STDIO:
            cmd, *args = server.command
            mcp_servers[server.name] = {
                "command": cmd,
                "args": list(args),
                "env": dict(server.env),
            }
        else:
            mcp_servers[server.name] = {
                "url": server.url,
                "headers": dict(server.headers),
            }
    return {"mcpServers": mcp_servers} if mcp_servers else {}


def _load_openhands_sdk() -> Any:
    try:
        return importlib.import_module("openhands.sdk")
    except ImportError as exc:
        raise HarnessError(
            "openhands-sdk is required for the OpenHands adapter; install the optional SDK before start()"
        ) from exc


async def _close_conversation_quietly(conversation: Any) -> None:
    try:
        if hasattr(conversation, "close"):
            await asyncio.to_thread(conversation.close)
    except Exception as exc:
        logger.debug("OpenHands Conversation close failed during teardown: %s", type(exc).__name__)


def _to_openhands_prompt(content: HarnessInput) -> str:
    value = json_value_to_builtin(content.content)
    if isinstance(value, str):
        return value
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


__all__ = ["ADAPTER_VERSION", "OpenHandsHarness"]
