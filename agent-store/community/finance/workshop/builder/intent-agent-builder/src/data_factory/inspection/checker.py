"""Model checkers for FEAT-003."""

from __future__ import annotations

from typing import Any, Protocol

from data_factory.inspection.config import ResolvedInspectionConfig
from data_factory.inspection.rules import (
    REASON_MODEL_INCOMPLETE,
    REASON_MODEL_MISMATCH,
    SampleRecord,
)


class ModelChecker(Protocol):
    def check(
        self,
        sample: SampleRecord,
        *,
        catalog: list[dict[str, str]],
        completeness_description: str,
        prompt: str | None,
    ) -> tuple[bool, str | None]:
        """Return (passed, reason_code)."""
        ...


def _intent_keywords(intent_name: str) -> set[str]:
    mapping = {
        "查余额": {"余额", "查余额", "账户余额", "查一下余额"},
        "转账": {"转账", "转给", "汇款", "转到"},
    }
    return mapping.get(intent_name, {intent_name})


def _is_incomplete_query(query: str) -> bool:
    return (
        query.endswith("……")
        or query.endswith("...")
        or query in {"那个那个", "嗯", "啊"}
        or set(query) <= {"…", ".", "。", " "}
    )


class MockModelChecker:
    """Deterministic checker for acceptance fixtures and simple heuristics."""

    @staticmethod
    def check(
        sample: SampleRecord,
        *,
        catalog: list[dict[str, str]],
        completeness_description: str,
        prompt: str | None,
    ) -> tuple[bool, str | None]:
        _ = (catalog, completeness_description, prompt)
        q = sample.query.strip()
        # incompleteness: ellipsis / truncation / filler-only
        if _is_incomplete_query(q):
            return False, REASON_MODEL_INCOMPLETE

        known = {"查余额", "转账"}
        labeled_known = [i for i in sample.intentlist if i in known]
        if not labeled_known:
            # Unknown intents (e.g. FEAT-001 fixtures): only completeness gated above.
            return True, None

        for intent in labeled_known:
            keys = _intent_keywords(intent)
            if any(k in q for k in keys):
                continue
            return False, REASON_MODEL_MISMATCH
        return True, None


class LlmModelChecker:
    """Thin adapter over injectable client returning pass/fail + reason."""

    def __init__(self, client: Any, inspection_llm: dict[str, Any] | None = None) -> None:
        self.client = client
        self.inspection_llm = inspection_llm or {}

    def check(
        self,
        sample: SampleRecord,
        *,
        catalog: list[dict[str, str]],
        completeness_description: str,
        prompt: str | None,
    ) -> tuple[bool, str | None]:
        result = self.client.inspect(
            query=sample.query,
            intentlist=sample.intentlist,
            catalog=catalog,
            completeness_description=completeness_description,
            prompt=prompt,
            llm=self.inspection_llm,
        )
        passed = bool(result.get("passed"))
        reason = result.get("reason")
        return passed, (None if passed else str(reason or REASON_MODEL_MISMATCH))


def build_model_checker(
    cfg: ResolvedInspectionConfig,
    *,
    inspection_llm: dict[str, Any] | None = None,
    llm_client: Any | None = None,
) -> ModelChecker:
    if cfg.checker_kind == "llm":
        if llm_client is None:
            from data_factory.inspection.llm_client import LlmInspectionClient

            llm_client = LlmInspectionClient(inspection_llm)
        return LlmModelChecker(llm_client, inspection_llm=inspection_llm)
    return MockModelChecker()
