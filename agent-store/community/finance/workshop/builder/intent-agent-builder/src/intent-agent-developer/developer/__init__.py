"""Configuration-limited Intent Agent Developer runtime contracts."""

from typing import TYPE_CHECKING, Any

from .assembly_skill import (
    ArtifactAssemblySkill,
    ArtifactOutput,
    AssemblyRequest,
    SubprocessArtifactValidator,
)
from .configuration_skill import (
    ConfigurationOutput,
    ConfigurationRequest,
    RouterConfigurationSkill,
)
from .optimization_skill import (
    ConfigurationChange,
    ConfigurationOptimizationSkill,
    EvaluationFinding,
    OptimizationOutput,
    OptimizationRequest,
)
from .prompt import SYSTEM_PROMPT
from .skills import (
    DeveloperSkill,
    DeveloperSkillRegistry,
    SkillName,
    SkillResult,
    SkillStatus,
)

if TYPE_CHECKING:
    from .binding import RuntimeBindingError, create_runtime_app
    from .runtime import (
        DeveloperAgentRuntime,
        DeveloperState,
        NextAction,
        create_developer_agent,
    )

_RUNTIME_EXPORTS = frozenset({"DeveloperAgentRuntime", "DeveloperState", "NextAction", "create_developer_agent"})
_BINDING_EXPORTS = frozenset({"RuntimeBindingError", "create_runtime_app"})


def __getattr__(name: str) -> Any:
    """Load SDK-backed runtime integration only when a caller requests it."""
    if name in _RUNTIME_EXPORTS:
        from . import runtime

        return getattr(runtime, name)
    if name in _BINDING_EXPORTS:
        from . import binding

        return getattr(binding, name)
    raise AttributeError(name)


__all__ = [
    "SYSTEM_PROMPT",
    "ArtifactAssemblySkill",
    "ArtifactOutput",
    "AssemblyRequest",
    "ConfigurationChange",
    "ConfigurationOptimizationSkill",
    "ConfigurationOutput",
    "ConfigurationRequest",
    "DeveloperAgentRuntime",
    "DeveloperSkill",
    "DeveloperSkillRegistry",
    "DeveloperState",
    "EvaluationFinding",
    "NextAction",
    "OptimizationOutput",
    "OptimizationRequest",
    "RouterConfigurationSkill",
    "RuntimeBindingError",
    "SkillName",
    "SkillResult",
    "SkillStatus",
    "SubprocessArtifactValidator",
    "create_developer_agent",
    "create_runtime_app",
]
