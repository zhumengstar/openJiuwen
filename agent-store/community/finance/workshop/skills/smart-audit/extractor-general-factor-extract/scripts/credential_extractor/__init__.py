"""凭证信息提取器入口模块"""

from .core import (
    CredentialExtractor,
    activate_prompt,
    extract,
    query_prompt,
    sync_prompt,
)
from .models import (
    ErrorCode,
    ExtractRequest,
    ExtractResult,
    MatchedStatus,
    PromptConfig,
    SkillConfig,
    VLConfig,
)

__version__ = "0.1.0"
__all__ = [
    "extract",
    "sync_prompt",
    "query_prompt",
    "activate_prompt",
    "CredentialExtractor",
    "ExtractResult",
    "ExtractRequest",
    "MatchedStatus",
    "VLConfig",
    "ErrorCode",
    "PromptConfig",
    "SkillConfig",
]
