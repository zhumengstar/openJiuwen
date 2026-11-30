"""Deployable runtime entry for an assembled IntentAgent artifact."""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import json
import logging
import os
import sys
from collections.abc import Mapping, Sequence
from pathlib import Path
from typing import Any

import yaml  # type: ignore[import-untyped]

from .catalog import IntentCatalog
from .configuration import IntentAgentConfigLoader
from .contracts import IntentRequest
from .core import IntentAgent
from .descriptor import RouterDescriptorRegistry
from .router import RouterRegistry
from .routers.vector_similarity.implementation import (
    JsonHttpKnowledgeServiceClient,
    OpenJiuwenQueryRewriteClient,
    VectorSimilarityRouter,
    VectorSimilarityWorkflow,
)

_STDOUT_LOGGER = logging.getLogger(f"{__name__}.stdout")
_STDERR_LOGGER = logging.getLogger(f"{__name__}.stderr")


def _configure_console_logging() -> None:
    """Preserve the CLI JSON streams while emitting standard log records."""
    for logger, stream in (
        (_STDOUT_LOGGER, sys.stdout),
        (_STDERR_LOGGER, sys.stderr),
    ):
        logger.handlers.clear()
        handler = logging.StreamHandler(stream)
        handler.setFormatter(logging.Formatter("%(message)s"))
        logger.addHandler(handler)
        logger.setLevel(logging.INFO)
        logger.propagate = False


class _SelfCheckKnowledgeService:
    def __init__(self, intent_name: str) -> None:
        self._intent_name = intent_name

    async def post(
        self,
        *,
        endpoint: str,
        headers: Mapping[str, str],
        payload: Mapping[str, Any],
        timeout: float,
    ) -> Mapping[str, Any]:
        del endpoint, headers, timeout
        if "candidates" in payload:
            candidates = payload["candidates"]
            if not isinstance(candidates, Sequence) or not candidates:
                return {"candidate_ids": []}
            first = candidates[0]
            if not isinstance(first, Mapping):
                return {"candidate_ids": []}
            return {"candidate_ids": [first["sample_id"]]}
        return {
            "candidates": [
                {
                    "sample_id": "artifact-self-check-001",
                    "intent_name": self._intent_name,
                    "content": str(payload.get("query", "artifact self check")),
                    "score": 1000.0,
                    "route": "artifact-self-check",
                }
            ]
        }


def _resource_root() -> Path:
    return Path(__file__).resolve().parent / "resources"


def create_agent(
    *,
    environment: Mapping[str, str] | None = None,
    self_check: bool = False,
) -> IntentAgent:
    """Load packaged resources and construct the selected IntentAgent."""
    package_root = Path(__file__).resolve().parent
    resources = _resource_root()
    public_config = yaml.safe_load((resources / "intent-agent.yaml").read_text(encoding="utf-8"))
    descriptors = RouterDescriptorRegistry.discover(package_root / "routers")
    runtime_config = IntentAgentConfigLoader(descriptors).load(
        public_config,
        environment=environment or os.environ,
    )
    catalog = IntentCatalog.from_path(resources / "standard-intents.jsonl")
    if runtime_config.router_type != "vector_similarity":
        raise ValueError(f"unsupported packaged Router: {runtime_config.router_type}")

    knowledge_service = (
        _SelfCheckKnowledgeService(catalog.intents[0].intent_name) if self_check else JsonHttpKnowledgeServiceClient()
    )
    routers = RouterRegistry()
    routers.register(
        runtime_config.router_type,
        VectorSimilarityRouter(
            VectorSimilarityWorkflow(
                OpenJiuwenQueryRewriteClient(
                    model_client_overrides={
                        "verify_ssl": False,
                    }
                    if self_check
                    else None,
                ),
                knowledge_service,
            )
        ),
    )
    return IntentAgent(
        catalog=catalog,
        registry=routers,
        router_type=runtime_config.router_type,
        mode=runtime_config.mode,
        router_config=runtime_config.router_config,
    )


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="intent-agent",
        description="Run the packaged IntentAgent.",
    )
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--query", help="Single-turn query")
    source.add_argument(
        "--request-file",
        type=Path,
        help="UTF-8 JSON file containing an IntentRequest, including optional context",
    )
    parser.add_argument(
        "--self-check",
        action="store_true",
        help="Use deterministic Knowledge Service; the default request is network-free",
    )
    return parser


def _request_from_args(args: argparse.Namespace) -> IntentRequest:
    if args.request_file is not None:
        value = json.loads(args.request_file.read_text(encoding="utf-8"))
        if not isinstance(value, Mapping):
            raise TypeError("request file must contain a JSON object")
        return IntentRequest.from_mapping(value)
    if args.query is not None:
        return IntentRequest(query=args.query)
    if args.self_check:
        return IntentRequest(query="artifact self check")
    raise ValueError("one of --query, --request-file, or --self-check is required")


async def _run(request: IntentRequest, *, self_check: bool) -> dict[str, object]:
    agent = create_agent(self_check=self_check)
    return (await agent.invoke(request)).to_dict()


def main(argv: Sequence[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    _configure_console_logging()
    try:
        request = _request_from_args(args)
        with contextlib.redirect_stdout(sys.stderr):
            response = asyncio.run(_run(request, self_check=args.self_check))
    except (OSError, TypeError, ValueError) as exc:
        _STDERR_LOGGER.error(
            "%s",
            json.dumps(
                {"status": "ERROR", "error": str(exc)},
                ensure_ascii=False,
            ),
        )
        return 2
    _STDOUT_LOGGER.info("%s", json.dumps(response, ensure_ascii=False))
    return 0 if response["status"] == "SUCCESS" else 2


if __name__ == "__main__":
    raise SystemExit(main())
