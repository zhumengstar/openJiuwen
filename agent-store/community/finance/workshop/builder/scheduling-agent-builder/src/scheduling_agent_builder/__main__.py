"""Local JSON entry point for one Builder request."""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
from pathlib import Path

from .developer import SchedulingAgentDeveloper
from .models import BuilderRequest
from .orchestrator import SchedulingAgentOrchestrator
from .service import serve_builder_agent


def main() -> None:
    parser = argparse.ArgumentParser(description="Scheduling Agent Builder")
    commands = parser.add_subparsers(dest="command", required=True)
    build = commands.add_parser("build", help="run one local BuilderRequest")
    build.add_argument("request", type=Path, help="path to a BuilderRequest JSON document")
    commands.add_parser("serve-developer", help="serve the Developer Agent over A2A")
    commands.add_parser("serve-orchestrator", help="serve the Orchestrator Agent over A2A")
    commands.add_parser("serve-web", help="serve the local Builder WebUI")
    args = parser.parse_args()
    if args.command == "serve-web":
        from .web import serve_webui

        serve_webui()
        return
    if args.command == "serve-developer":
        asyncio.run(serve_builder_agent("developer"))
        return
    if args.command == "serve-orchestrator":
        asyncio.run(serve_builder_agent("orchestrator"))
        return
    request = BuilderRequest.model_validate_json(args.request.read_text(encoding="utf-8"))
    result = asyncio.run(SchedulingAgentOrchestrator(SchedulingAgentDeveloper()).build(request))
    json.dump(result.model_dump(mode="json"), sys.stdout, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
