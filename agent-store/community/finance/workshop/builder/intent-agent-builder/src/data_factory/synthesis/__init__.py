"""Data synthesis (FEAT-002)."""

from data_factory.synthesis.config import (
    DEFAULT_MAX_QUERY_CHARS,
    DEFAULT_STYLE_DESCRIPTION,
    DEFAULT_STYLE_NAME,
    DEFAULT_TARGET_COUNT,
    ResolvedSynthesisConfig,
    build_default_synthesis_system_prompt,
    resolve_synthesis_config,
)
from data_factory.synthesis.generator import (
    Generator,
    LlmClient,
    LlmGenerator,
    MockGenerator,
    Sample,
    ShortfallGenerator,
    build_generator,
)

__all__ = [
    "DEFAULT_MAX_QUERY_CHARS",
    "DEFAULT_STYLE_DESCRIPTION",
    "DEFAULT_STYLE_NAME",
    "DEFAULT_TARGET_COUNT",
    "Generator",
    "LlmClient",
    "LlmGenerator",
    "MockGenerator",
    "ResolvedSynthesisConfig",
    "Sample",
    "ShortfallGenerator",
    "build_default_synthesis_system_prompt",
    "build_generator",
    "resolve_synthesis_config",
]
