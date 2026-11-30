"""Public surface of the Router-agnostic IntentAgent core."""

from .catalog import CatalogValidationError, IntentCatalog, RequestScopeError
from .configuration import (
    IntentAgentConfigLoader,
    IntentAgentConfiguration,
    IntentAgentConfigurationError,
)
from .contracts import (
    IntentAgentResponse,
    IntentError,
    IntentErrorCode,
    IntentMode,
    IntentReason,
    IntentRequest,
    IntentResult,
    IntentRoute,
    Message,
    ResponseStatus,
    StandardIntent,
)
from .core import IntentAgent
from .descriptor import (
    RouterDescriptor,
    RouterDescriptorError,
    RouterDescriptorRegistry,
)
from .openjiuwen_adapter import OpenJiuwenIntentAgentAdapter
from .router import (
    IntentRouter,
    InvalidRouterResponse,
    RouterConfigurationError,
    RouterRegistry,
    RouterRegistryError,
    validate_router_result,
)
from .routers.vector_similarity.implementation import (
    IntentCandidate,
    JsonHttpKnowledgeServiceClient,
    SampleCandidate,
    VectorConfigurationError,
    VectorDecisionConfig,
    VectorIntentDecisionEngine,
    VectorSimilarityRouter,
    VectorSimilarityWorkflow,
    VectorWorkflowConfig,
    VectorWorkflowError,
)
from .schema_contract import RouterConfigContract, RouterContractError

__all__ = [
    "CatalogValidationError",
    "IntentAgent",
    "IntentAgentConfigLoader",
    "IntentAgentConfiguration",
    "IntentAgentConfigurationError",
    "IntentAgentResponse",
    "IntentCandidate",
    "IntentCatalog",
    "IntentError",
    "IntentErrorCode",
    "IntentMode",
    "IntentReason",
    "IntentRequest",
    "IntentResult",
    "IntentRoute",
    "IntentRouter",
    "InvalidRouterResponse",
    "JsonHttpKnowledgeServiceClient",
    "Message",
    "OpenJiuwenIntentAgentAdapter",
    "RequestScopeError",
    "ResponseStatus",
    "RouterConfigContract",
    "RouterConfigurationError",
    "RouterContractError",
    "RouterDescriptor",
    "RouterDescriptorError",
    "RouterDescriptorRegistry",
    "RouterRegistry",
    "RouterRegistryError",
    "SampleCandidate",
    "StandardIntent",
    "VectorConfigurationError",
    "VectorDecisionConfig",
    "VectorIntentDecisionEngine",
    "VectorSimilarityRouter",
    "VectorSimilarityWorkflow",
    "VectorWorkflowConfig",
    "VectorWorkflowError",
    "validate_router_result",
]
