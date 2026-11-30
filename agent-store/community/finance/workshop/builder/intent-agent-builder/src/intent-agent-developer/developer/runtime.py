"""State-aware ReActAgent assembly boundary."""

from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import asdict, dataclass, field, is_dataclass
from pathlib import Path
from types import MappingProxyType
from typing import Any, cast

from intent_agent.descriptor import RouterDescriptorRegistry
from openjiuwen.core.foundation.tool import LocalFunction, ToolCard  # type: ignore[import-untyped]
from openjiuwen.core.single_agent import (  # type: ignore[import-untyped]
    AgentCard,
    ReActAgent,
    ReActAgentConfig,
)

from .assembly_skill import ArtifactAssemblySkill
from .configuration_skill import RouterConfigurationSkill
from .optimization_skill import ConfigurationOptimizationSkill
from .prompt import SYSTEM_PROMPT
from .skills import DeveloperSkill, DeveloperSkillRegistry, SkillName, SkillResult, SkillStatus


@dataclass(frozen=True, slots=True)
class DeveloperState:
    router_type: str | None = None
    mode: str | None = None
    standard_intents_jsonl: str | None = None
    router_config: Mapping[str, Any] | None = None
    artifact_path: str | None = None
    evaluation_materials: Any = None
    skill_results: Mapping[str, SkillResult] = field(default_factory=lambda: MappingProxyType({}))


@dataclass(frozen=True, slots=True)
class NextAction:
    skill: SkillName | None
    missing_inputs: tuple[str, ...] = ()
    complete: bool = False


class DeveloperAgentRuntime:
    """Own Developer ReActAgent assembly and state-aware Skill selection."""

    def __init__(self, registry: DeveloperSkillRegistry) -> None:
        self.registry = registry

    @staticmethod
    def react_config(base: ReActAgentConfig | None = None) -> ReActAgentConfig:
        """Preserve model settings while enforcing the Developer prompt."""
        config = (base or ReActAgentConfig()).model_copy(deep=True)
        config.prompt_template = [{"role": "system", "content": SYSTEM_PROMPT}]
        return config

    @staticmethod
    def _tool_result(result: SkillResult) -> dict[str, Any]:
        output = asdict(result.output) if is_dataclass(result.output) else result.output  # type: ignore[arg-type]
        return {
            "status": result.status.value,
            "output": output,
            "missing_inputs": list(result.missing_inputs),
            "error": result.error,
        }

    @classmethod
    def _tool(cls, skill: DeveloperSkill) -> LocalFunction:
        async def invoke(**inputs: Any) -> dict[str, Any]:
            return cls._tool_result(await skill.invoke_tool(**inputs))

        card = ToolCard(
            id=f"intent-agent-developer-{skill.name.value}",
            name=skill.name.value,
            description=skill.description,
            input_params=dict(skill.input_schema),
            stateless=False,
        )
        return LocalFunction(card=card, func=invoke)

    def create_react_agent(
        self,
        config: ReActAgentConfig | None = None,
        *,
        card: AgentCard | None = None,
    ) -> ReActAgent:
        """Create and fully bind the installed SDK ReActAgent in this module."""
        agent = ReActAgent(
            card=card
            or AgentCard(
                id="intent-agent-developer",
                name="Intent Agent Developer",
                description="Configuration-limited Intent Agent Developer",
            )
        )
        agent.configure(self.react_config(config))
        for skill in self.registry.skills:
            tool = self._tool(skill)
            registration = agent.ability_manager.add_ability(tool.card, tool)
            if not registration.added:
                raise RuntimeError(f"failed to register Developer Skill: {skill.name.value}")
        return agent

    def next_action(self, state: DeveloperState) -> NextAction:
        common_fields = (
            ("router.type", state.router_type),
            ("mode", state.mode),
            ("standard_intents.jsonl", state.standard_intents_jsonl),
        )
        missing_common: list[str] = []
        for name, value in common_fields:
            if not value:
                missing_common.append(name)
        common = tuple(missing_common)
        if common:
            return NextAction(None, common)
        if state.router_config is None:
            return self._action(SkillName.CONFIGURE, state)
        if state.artifact_path is None:
            return self._action(SkillName.ASSEMBLE, state)
        if state.evaluation_materials is not None:
            return self._action(SkillName.OPTIMIZE, state)
        return NextAction(None, complete=True)

    def _action(self, name: SkillName, state: DeveloperState) -> NextAction:
        missing = self.registry.get(name).missing_inputs(state)
        return NextAction(name if not missing else None, missing)

    async def execute_next(self, state: DeveloperState) -> SkillResult:
        action = self.next_action(state)
        if action.missing_inputs:
            return SkillResult(SkillStatus.NEEDS_INPUT, missing_inputs=action.missing_inputs)
        if action.complete or action.skill is None:
            return SkillResult(SkillStatus.SUCCESS, output={"complete": True})
        return await self.registry.get(action.skill).invoke(state)


def create_developer_agent(
    template_root: str | Path,
    config: ReActAgentConfig | None = None,
    *,
    assembly_validator: Callable[[Path], Mapping[str, Any]] | None = None,
) -> ReActAgent:
    """Create a fully assembled Developer Agent from one template root.

    ``assembly_validator`` is an optional test/assembly-layer seam (FEAT-005
    review fix): when omitted the production ``SubprocessArtifactValidator``
    (wheel build + isolated install + self-check) is used unchanged.
    """

    router_root = Path(template_root) / "src" / "intent-agent-developer" / "intent_agent" / "routers"
    configuration = RouterConfigurationSkill(RouterDescriptorRegistry.discover(router_root))
    assembly = ArtifactAssemblySkill(validator=assembly_validator)
    optimization = ConfigurationOptimizationSkill(configuration, assembly)
    skills = cast(
        tuple[DeveloperSkill, ...],
        (configuration, assembly, optimization),
    )
    runtime = DeveloperAgentRuntime(DeveloperSkillRegistry(skills))
    return runtime.create_react_agent(config)
