"""Sample generators for FEAT-002."""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any, Protocol

from data_factory.synthesis.config import (
    ResolvedSynthesisConfig,
    build_default_synthesis_system_prompt,
)


@dataclass
class Sample:
    query: str
    context: str
    intentlist: list[str]

    def as_dict(self) -> dict[str, Any]:
        return {
            "query": self.query,
            "context": self.context,
            "intentlist": list(self.intentlist),
        }


class Generator(Protocol):
    def generate(
        self,
        *,
        intent_name: str,
        intent_description: str,
        target_count: int,
        style_name: str,
        style_description: str,
        prompt: str | None,
        max_query_chars: int = 20,
    ) -> list[Sample]:
        ...


class MockGenerator:
    """Deterministic generator: returns exactly target_count valid samples."""

    @staticmethod
    def generate(
        *,
        intent_name: str,
        intent_description: str,
        target_count: int,
        style_name: str,
        style_description: str,
        prompt: str | None,
        max_query_chars: int = 20,
    ) -> list[Sample]:
        _ = (intent_description, style_name, style_description, prompt, max_query_chars)
        return [
            Sample(
                query=f"mock:{intent_name}:{i + 1}",
                context="",
                intentlist=[intent_name],
            )
            for i in range(target_count)
        ]


class ShortfallGenerator:
    """Returns fewer samples than target (for VER-004)."""

    def __init__(self, return_count: int = 1) -> None:
        self.return_count = return_count

    def generate(
        self,
        *,
        intent_name: str,
        intent_description: str,
        target_count: int,
        style_name: str,
        style_description: str,
        prompt: str | None,
        max_query_chars: int = 20,
    ) -> list[Sample]:
        _ = (intent_description, style_name, style_description, prompt, max_query_chars)
        n = min(self.return_count, target_count)
        return [
            Sample(
                query=f"short:{intent_name}:{i + 1}",
                context="",
                intentlist=[intent_name],
            )
            for i in range(n)
        ]


class LlmClient(Protocol):
    def complete(self, *, system: str, user: str, n: int) -> list[str]:
        """Return up to n query strings."""
        ...


def _split_query_lines(block: str) -> list[str]:
    """Split one LLM completion into candidate query lines."""
    out: list[str] = []
    for raw in str(block or "").splitlines():
        line = raw.strip().strip("\"'“”")
        if not line:
            continue
        # Drop common list prefixes: "1.", "1)", "-", "*"
        line = re.sub(r"^\s*(?:\d+[\.\)、]|[-*•])\s*", "", line).strip()
        if line:
            out.append(line)
    return out


class LlmGenerator:
    """Thin adapter over an injectable LlmClient."""

    def __init__(self, client: LlmClient, synthesis_llm: dict[str, Any] | None = None) -> None:
        self.client = client
        self.synthesis_llm = synthesis_llm or {}

    def generate(
        self,
        *,
        intent_name: str,
        intent_description: str,
        target_count: int,
        style_name: str,
        style_description: str,
        prompt: str | None,
        max_query_chars: int = 20,
    ) -> list[Sample]:
        system = prompt or build_default_synthesis_system_prompt(
            style_name=style_name,
            style_description=style_description,
            max_query_chars=max_query_chars,
        )
        user = (
            f"意图名称：{intent_name}\n"
            f"意图描述：{intent_description}\n"
            f"请生成 {target_count} 条符合上述句式与意图的用户 query；"
            f"每条不超过 {max_query_chars} 个字；"
            f"每行只写一条 query，不要编号与解释。"
        )
        # One completion is enough: remote models often return N lines in one reply.
        # Calling n=target_count would discard multi-line blocks as "overlong".
        blocks = self.client.complete(system=system, user=user, n=1)
        queries: list[str] = []
        for block in blocks:
            parts = _split_query_lines(str(block))
            if parts:
                queries.extend(parts)
            else:
                text = str(block).strip()
                if text:
                    queries.append(text)
        samples: list[Sample] = []
        for q in queries:
            if len(samples) >= target_count:
                break
            text = str(q).strip()
            if not text or len(text) > max_query_chars:
                continue
            samples.append(Sample(query=text, context="", intentlist=[intent_name]))
        return samples


def build_generator(
    cfg: ResolvedSynthesisConfig,
    *,
    synthesis_llm: dict[str, Any] | None = None,
    llm_client: LlmClient | None = None,
) -> Generator:
    if cfg.generator_kind == "shortfall":
        return ShortfallGenerator()
    if cfg.generator_kind == "llm":
        if llm_client is None:
            # Build from synthesis_llm via openjiuwen-core (hard dependency)
            from data_factory.synthesis.llm_client import OpenAISynthesisClient

            llm_client = OpenAISynthesisClient(synthesis_llm or {})
        return LlmGenerator(llm_client, synthesis_llm=synthesis_llm)
    return MockGenerator()
