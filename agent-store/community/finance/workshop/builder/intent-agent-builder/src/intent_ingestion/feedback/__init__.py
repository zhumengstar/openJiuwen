"""Human-readable evidence and non-executing remediation suggestions."""

from .feedback import (
    FeedbackResult,
    FindingFeedback,
    SuggestedAction,
    SuggestionPort,
    build_feedback,
)

__all__ = [
    "FeedbackResult",
    "FindingFeedback",
    "SuggestedAction",
    "SuggestionPort",
    "build_feedback",
]
