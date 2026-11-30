"""Independent A2A service processes for the two Builder Agents."""

from __future__ import annotations

import os
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

from .a2a import create_developer_a2a_server, create_orchestrator_a2a_server
from .agents import BuilderAgentSettings, create_developer_agent, create_orchestrator_agent
from .developer import SchedulingAgentDeveloper
from .orchestrator import SchedulingAgentOrchestrator
from .remote import A2ADeveloperClient
from .transport_policy import (
    loopback_service_url,
    require_loopback_host,
    require_permitted_service_url,
)


class BuilderServiceSettings(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    host: str = "127.0.0.1"
    developer_port: int = Field(default=18110, ge=1, le=65535)
    orchestrator_port: int = Field(default=18111, ge=1, le=65535)
    developer_a2a_url: str | None = None

    @field_validator("host")
    @classmethod
    def reject_external_cleartext_listener(cls, value: str) -> str:
        return require_loopback_host(value)

    @field_validator("developer_a2a_url")
    @classmethod
    def require_secure_remote_developer(cls, value: str | None) -> str | None:
        return require_permitted_service_url(value) if value else value

    @classmethod
    def from_env(cls) -> BuilderServiceSettings:
        return cls(
            host=os.getenv("SCHEDULING_BUILDER_HOST", "127.0.0.1"),
            developer_port=int(os.getenv("SCHEDULING_DEVELOPER_PORT", "18110")),
            orchestrator_port=int(os.getenv("SCHEDULING_ORCHESTRATOR_PORT", "18111")),
            developer_a2a_url=os.getenv("SCHEDULING_DEVELOPER_A2A_URL") or None,
        )


async def serve_builder_agent(kind: Literal["developer", "orchestrator"]) -> None:
    service = BuilderServiceSettings.from_env()
    agent_settings = BuilderAgentSettings.from_env()
    if kind == "developer":
        developer = SchedulingAgentDeveloper()
        agent = await create_developer_agent(developer, agent_settings)
        port = service.developer_port
        server = create_developer_a2a_server(
            agent,
            interface_url=loopback_service_url(service.host, port, "/a2a/jsonrpc/"),
        )
        await server.start(host=service.host, port=port)
        return

    remote_developer = None
    if service.developer_a2a_url:
        remote_developer = await A2ADeveloperClient.connect(service.developer_a2a_url)
        developer_client = remote_developer
    else:
        developer_client = SchedulingAgentDeveloper()
    try:
        orchestrator = SchedulingAgentOrchestrator(developer_client)
        agent = await create_orchestrator_agent(orchestrator, agent_settings)
        port = service.orchestrator_port
        server = create_orchestrator_a2a_server(
            agent,
            interface_url=loopback_service_url(service.host, port, "/a2a/jsonrpc/"),
        )
        await server.start(host=service.host, port=port)
    finally:
        if remote_developer is not None:
            await remote_developer.close()
