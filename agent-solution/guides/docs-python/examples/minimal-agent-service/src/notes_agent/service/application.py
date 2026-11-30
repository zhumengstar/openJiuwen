from __future__ import annotations

from typing import Any

from agent_runtime.bootstrap.a2a_app import create_a2a_app

from ..agent.definition import AGENT_ID
from .configuration import HostConfig, build_handler, load_runtime_config


def build_app(config: HostConfig | None = None) -> Any:
    host = config or HostConfig.load()
    return create_a2a_app(
        build_handler(host),
        name=AGENT_ID,
        config=load_runtime_config(),
    )


def main() -> None:
    import uvicorn

    host = HostConfig.load()
    uvicorn.run(build_app(host), host=host.host, port=host.port)


if __name__ == "__main__":
    main()
