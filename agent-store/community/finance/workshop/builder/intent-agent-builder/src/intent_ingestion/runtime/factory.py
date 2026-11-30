"""Composition root for the deployable Intent Ingestion Agent."""

from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path

from openjiuwen.core.common.logging import llm_logger, prompt_logger
from openjiuwen.core.foundation.llm import (
    Model,
    ModelClientConfig,
    ModelRequestConfig,
)
from openjiuwen.core.single_agent import ReActAgent, ReActAgentConfig
from openjiuwen.core.single_agent.schema.agent_card import AgentCard

from ..intelligence.openjiuwen_model import (
    OpenJiuwenCandidateDiscoverer,
    OpenJiuwenCatalogReviser,
    OpenJiuwenConflictReviewer,
)
from ..service import IntentIngestionService
from .online_agent import IntentIngestionAgent


@dataclass(frozen=True, slots=True)
class ModelSettings:
    """Model settings supplied by deployment configuration."""

    provider: str
    model: str
    api_base: str
    api_key: str = field(repr=False)
    verify_ssl: bool = True
    ssl_cert: str | None = None
    timeout: float = 120.0
    temperature: float = 0.0
    enable_process_model_content_logs: bool = False


def create_intent_ingestion_agent(
    storage_root: str | Path,
    material_root: str | Path,
    settings: ModelSettings,
) -> IntentIngestionAgent:
    """Create one fully configured Agent and its domain dependencies."""

    # agent-core v0.1.16 emits full prompts and responses at INFO. The prompts
    # contain the Intent catalog, so deployment must opt in to content logs.
    model_log_level = 20 if settings.enable_process_model_content_logs else 50
    llm_logger.set_level(model_log_level)
    prompt_logger.set_level(model_log_level)

    client_config = ModelClientConfig(
        client_provider=settings.provider,
        api_key=settings.api_key,
        api_base=settings.api_base,
        verify_ssl=settings.verify_ssl,
        ssl_cert=settings.ssl_cert,
        timeout=settings.timeout,
    )
    request_config = ModelRequestConfig(
        model=settings.model,
        temperature=settings.temperature,
        top_p=1,
    )
    model = Model(client_config, request_config)
    service = IntentIngestionService(
        storage_root,
        candidate_discovery=OpenJiuwenCandidateDiscoverer(model),
        conflict_reviewer=OpenJiuwenConflictReviewer(model),
        catalog_reviser=OpenJiuwenCatalogReviser(model),
    )

    react_agent = ReActAgent(
        AgentCard(
            name="Intent Ingestion Agent",
            description="验收分层 Intent 清单，并根据已确认问题生成受控修订版本",
        )
    )
    react_config = (
        ReActAgentConfig()
        .configure_model_client(
            provider=settings.provider,
            api_key=settings.api_key,
            api_base=settings.api_base,
            model_name=settings.model,
            verify_ssl=settings.verify_ssl,
        )
        .configure_prompt_template(
            [
                {
                    "role": "system",
                    "content": (
                        "你负责理解 Intent Ingestion 任务操作。只输出调用方要求的"
                        "结构化 JSON，不访问文件系统或执行 Shell。"
                    ),
                }
            ]
        )
        .configure_max_iterations(3)
    )
    # configure_model_client does not expose the certificate path in
    # agent-core v0.1.16. Reuse the complete client configuration so the
    # semantic checks and natural-language entry point share TLS settings.
    react_config.model_client_config = client_config
    react_config.model_config_obj = request_config
    react_agent.configure(react_config)
    return IntentIngestionAgent(
        service,
        react_agent=react_agent,
        allowed_material_roots=(material_root,),
    )
