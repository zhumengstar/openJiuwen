"""IntentRouter SPI implementation composing FEAT-003 and FEAT-004."""

from __future__ import annotations

from intent_agent.catalog import IntentCatalog
from intent_agent.contracts import IntentMode, IntentRequest, IntentResult, RouterConfig
from intent_agent.router import RouterConfigurationError

from .contracts import VectorConfigurationError, VectorWorkflowConfig
from .decision import VectorDecisionConfig, VectorIntentDecisionEngine
from .workflow import VectorSimilarityWorkflow


class VectorSimilarityRouter:
    def __init__(
        self,
        workflow: VectorSimilarityWorkflow,
        decision_engine: VectorIntentDecisionEngine | None = None,
    ) -> None:
        self._workflow = workflow
        self._decision_engine = decision_engine or VectorIntentDecisionEngine()

    async def route(
        self,
        request: IntentRequest,
        mode: IntentMode,
        config: RouterConfig,
        catalog: IntentCatalog,
    ) -> IntentResult:
        try:
            workflow_config = VectorWorkflowConfig.from_mapping(config)
            decision_config = VectorDecisionConfig.from_mapping(config)
        except VectorConfigurationError as exc:
            raise RouterConfigurationError(str(exc)) from exc
        allowed = catalog.resolve_scope(request)
        samples = await self._workflow.run(
            request,
            catalog,
            allowed,
            workflow_config,
        )
        candidates = self._decision_engine.aggregate(
            samples,
            catalog,
            allowed,
            decision_config,
        )
        return self._decision_engine.decide(mode, candidates, decision_config)
