"""
bond-assistant OpenJiuwen Agent 入口（对齐 EDPAgent：skill + MCP）。

公开接口：
  initialize_bond_agent()  — 启动时调用一次
  agent_stream()           — 对话流式入口
  clear_agent_session()    — 删除会话记忆
"""

from __future__ import annotations

import logging
from collections.abc import AsyncGenerator
from pathlib import Path
from typing import Any

from bond_assistant.agent_rule import AgentRuleConfig, load_agent_rule
from bond_assistant.config import bond_assistant_root, get_settings
from bond_assistant.workshop_loader import get_loaded_workshop, load_workshop

logger = logging.getLogger(__name__)

_agent = None
_agent_rule: AgentRuleConfig | None = None
_AGENT_RULE_PATH = Path(__file__).resolve().parent / "AgentRule.md"


def _build_checkpointer_config(settings, root: Path):
    from openjiuwen.core.session.checkpointer.checkpointer import CheckpointerConfig

    cp_type = (settings.checkpointer_type or "persistence").lower()
    if cp_type == "redis":
        try:
            import openjiuwen.extensions.checkpointer.redis.checkpointer  # noqa: F401
        except Exception as exc:
            logger.warning("[bond-assistant] Redis checkpointer 扩展不可用，回退 persistence: %s", exc)
            cp_type = "persistence"
        else:
            url = (settings.redis_url or "").strip()
            if not url:
                logger.warning("[bond-assistant] 未配置 BOND_AGENT_REDIS_URL，回退 persistence")
                cp_type = "persistence"
            else:
                return CheckpointerConfig(
                    type="redis",
                    conf={
                        "connection": {
                            "url": url,
                            "connection_args": {"protocol": 2},
                        },
                        "ttl": {
                            "default_ttl": int(settings.redis_ttl_minutes or 1440),
                            "refresh_on_read": True,
                        },
                    },
                )

    if cp_type == "in_memory":
        return CheckpointerConfig(type="in_memory", conf={})

    db_path = Path(settings.checkpointer_path or "data/bond_checkpointer.db")
    if not db_path.is_absolute():
        db_path = root / db_path
    db_path.parent.mkdir(parents=True, exist_ok=True)
    return CheckpointerConfig(
        type="persistence",
        conf={"db_type": "sqlite", "db_path": str(db_path)},
    )


async def initialize_bond_agent() -> None:
    """应用启动时调用一次：Runner + Checkpointer + ReActAgent + workshop skill/MCP。"""
    global _agent, _agent_rule
    if _agent is not None:
        return

    settings = get_settings()
    root = bond_assistant_root()
    if not settings.llm_api_base or not settings.llm_model_name:
        logger.warning("[bond-assistant] LLM 未配置，/api/v1/chat/stream 不可用")

    from openjiuwen.core.runner import Runner
    from openjiuwen.core.runner.runner_config import DEFAULT_RUNNER_CONFIG
    from openjiuwen.core.single_agent import AgentCard, ReActAgent, ReActAgentConfig
    from openjiuwen.core.sys_operation import (
        LocalWorkConfig,
        OperationMode,
        SysOperationCard,
    )

    try:
        _agent_rule = load_agent_rule(_AGENT_RULE_PATH)
        system_prompt = _agent_rule.markdown_body
    except FileNotFoundError:
        _agent_rule = AgentRuleConfig(
            markdown_body="你是债券群聊报价解析助手。须按已注册 skill 指引，通过 MCP 工具完成解析。"
        )
        system_prompt = _agent_rule.markdown_body

    runner_config = DEFAULT_RUNNER_CONFIG.model_copy(deep=True)
    runner_config.checkpointer_config = _build_checkpointer_config(settings, root)
    Runner.set_config(runner_config)
    await Runner.start()
    logger.info(
        "[bond-assistant] Runner 已启动，Checkpointer=%s",
        settings.checkpointer_type,
    )

    sysop_card = SysOperationCard(
        mode=OperationMode.LOCAL,
        work_config=LocalWorkConfig(work_dir=str(root)),
    )
    Runner.resource_mgr.add_sys_operation(sysop_card)

    card = AgentCard(id=settings.agent_id, name=settings.agent_name)
    agent = ReActAgent(card=card)
    config = ReActAgentConfig()
    if settings.llm_api_base and settings.llm_model_name:
        config = (
            config.configure_model_client(
                provider=settings.llm_provider,
                api_key=settings.llm_api_key,
                api_base=settings.llm_api_base,
                model_name=settings.llm_model_name,
                verify_ssl=settings.llm_verify_ssl,
            )
            .configure_prompt_template([{"role": "system", "content": system_prompt}])
            .configure_max_iterations(settings.max_iterations)
        )
        if hasattr(config, "model_client_config") and config.model_client_config is not None:
            config.model_client_config.timeout = settings.llm_timeout
    else:
        config = config.configure_prompt_template([{"role": "system", "content": system_prompt}])
        config = config.configure_max_iterations(settings.max_iterations)

    if hasattr(config, "configure_context_engine"):
        config = config.configure_context_engine(
            max_context_message_num=settings.context_max_messages,
            default_window_round_num=settings.context_window_rounds,
            enable_reload=True,
        )

    config.sys_operation_id = sysop_card.id
    agent.configure(config)

    loaded = await load_workshop(agent, settings)

    _agent = agent
    logger.info(
        "[bond-assistant] Agent 初始化完成：skills=%s mcps=%s",
        loaded.skills,
        loaded.mcps,
    )


def _get_agent():
    if _agent is None:
        raise RuntimeError("bond-assistant Agent 未初始化，请先 await initialize_bond_agent()")
    return _agent


async def clear_agent_session(conv_id: str) -> None:
    """清除 OpenJiuwen 侧会话记忆（Checkpointer + ContextEngine）。"""
    agent = _get_agent()
    cid = (conv_id or "").strip()
    if not cid:
        return
    if hasattr(agent, "clear_session"):
        await agent.clear_session(cid)
        return
    from openjiuwen.core.runner import Runner

    await Runner.release(cid)


async def agent_stream(
    query: str,
    conv_id: str,
    context: dict | None = None,
) -> AsyncGenerator[dict[str, Any], None]:
    """对话流式入口，yield 简化事件 dict（type + content）。"""
    agent = _get_agent()
    settings = get_settings()
    loaded = get_loaded_workshop()
    if not loaded.skills or not loaded.mcps:
        yield {
            "type": "error",
            "content": "workshop skill/MCP 未加载，请检查 deploy 与 resolve",
        }
        return
    if not settings.llm_api_base:
        yield {
            "type": "error",
            "content": "LLM 未配置，请设置 BOND_QUOTE_API_URL / MODEL_ID",
        }
        return

    from openjiuwen.core.session.agent import create_agent_session

    session = create_agent_session(session_id=conv_id, card=agent.card)
    await session.pre_run(inputs={"query": query, "context": context or {}})

    yield {"type": "conversation_start", "content": ""}

    final_parts: list[str] = []
    stream_inputs = {"query": query, "conversation_id": conv_id}
    try:
        async for raw_event in agent.stream(inputs=stream_inputs, session=session):
            etype = getattr(raw_event, "type", None) or type(raw_event).__name__
            content = getattr(raw_event, "content", None)
            payload = getattr(raw_event, "payload", None)
            if content is None and isinstance(payload, dict):
                content = payload.get("content") or payload.get("answer")
            if content is not None and not isinstance(content, str):
                content = str(content)
            if etype in ("answer", "llm_output", "final_answer_chunk") and content:
                final_parts.append(content)
                yield {"type": "final_answer_chunk", "content": content}
            elif etype == "tool_start":
                name = ""
                if isinstance(payload, dict):
                    name = str(payload.get("plugin") or payload.get("name") or "")
                yield {"type": "tool_start", "content": name or "tool"}
            elif etype == "tool_end":
                yield {"type": "tool_end", "content": content or ""}
    finally:
        if hasattr(session, "post_run"):
            try:
                await session.post_run()
            except Exception:
                logger.exception("[bond-assistant] session.post_run 失败 conv_id=%s", conv_id)

    yield {"type": "final_answer_end", "content": "".join(final_parts)}
    yield {"type": "conversation_end", "content": ""}
