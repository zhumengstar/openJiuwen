"""Evaluation Agent 进程入口：``python -m evaluation_agent --config <yaml>``。

按统一部署配置装配后，并列运行 AgentApp（uvicorn）与 A2A 服务端，
两者共享同一业务实例。
"""

from __future__ import annotations

import argparse
import asyncio

from evaluation_agent.assembly import assemble, parse_a2a_listen
from evaluation_agent.config import load_deployment_config


async def _serve_all(config_path: str) -> None:
    import uvicorn

    config = load_deployment_config(config_path)
    assembly = await assemble(config)
    app_server = uvicorn.Server(
        uvicorn.Config(
            assembly.agent_app.app,
            host=config.listen.host,
            port=config.listen.port,
            log_level="info",
        )
    )
    a2a_host, a2a_port = parse_a2a_listen(config.a2a.interface_url)
    await asyncio.gather(
        app_server.serve(),
        assembly.a2a_server.start(host=a2a_host, port=a2a_port, log_level="warning"),
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="Run the Evaluation Agent process")
    parser.add_argument("--config", required=True, help="统一部署配置 YAML 路径")
    args = parser.parse_args()
    asyncio.run(_serve_all(args.config))


if __name__ == "__main__":
    main()
