# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""ContextEngine processor that keeps one root projection per ontology.

The tool-layer ledger and the history collapse both act on messages before the
window is assembled. Neither can see what the window itself ends up holding:
copies added during the current run, or copies a compressor reintroduced. This
processor runs at window materialisation, which makes it the last place a
duplicate can still be removed before the request is sent.

It is deliberately the *narrowest* of the layers. It rewrites nothing except
message content it can positively recognise as a root catalog, and it always
keeps the newest copy, so the model never loses access to the knowledge -- only
to the repetitions of it.
"""

from __future__ import annotations

import copy as copy_module
from typing import Any, Dict, List, Optional, Tuple

from pydantic import BaseModel, Field

from ontology.root_projection import build_collapsed_root_projection_stub
from utils.logging import get_logger

from ..shared.projection_history import find_root_projection

logger = get_logger("jiuwen.projection_window")

PROJECTION_AWARE_WINDOW_PROCESSOR_TYPE = "ProjectionAwareWindowProcessor"

_PROCESSOR_CLASS: Any = None


class ProjectionAwareWindowProcessorConfig(BaseModel):
    """Configuration for :data:`PROJECTION_AWARE_WINDOW_PROCESSOR_TYPE`.

    The engine converts processor configuration from ``Tuple[str, BaseModel]``
    only; handing it a plain dict silently drops every field, so this model is
    what callers must construct.
    """

    enabled: bool = Field(
        default=True,
        description="Disable to send the window through untouched.",
    )

    max_full_projections_per_ontology: int = Field(
        default=1,
        gt=0,
        description=(
            "How many full copies of one ontology's root catalog may stay in the"
            " window. The newest copies are the ones kept."
        ),
    )


def build_projection_aware_window_processor_config(
    *,
    enabled: bool = True,
    max_full_projections_per_ontology: int = 1,
) -> Optional[Tuple[str, BaseModel]]:
    """Return the ``context_processors`` entry, or ``None`` without openJiuwen."""

    if not register_projection_aware_window_processor():
        return None
    return (
        PROJECTION_AWARE_WINDOW_PROCESSOR_TYPE,
        ProjectionAwareWindowProcessorConfig(
            enabled=enabled,
            max_full_projections_per_ontology=max_full_projections_per_ontology,
        ),
    )


def register_projection_aware_window_processor() -> Optional[Any]:
    """Define and register the processor against the running openJiuwen build.

    The class is built here rather than at import time because the backend has
    to stay importable without the openJiuwen wheel installed -- unit tests and
    tooling load these modules with no runtime present.
    """

    global _PROCESSOR_CLASS  # pylint: disable=global-statement
    if _PROCESSOR_CLASS is not None:
        return _PROCESSOR_CLASS
    try:
        from openjiuwen.core.context_engine import ContextProcessor, ContextEngine
    except Exception:  # pragma: no cover - depends on the installed runtime
        logger.debug("openJiuwen context engine unavailable; projection window disabled")
        return None

    @ContextEngine.register_processor()
    class ProjectionAwareWindowProcessor(ContextProcessor):  # type: ignore[misc]
        """Collapse repeated root catalogs in the outgoing context window."""

        async def trigger_get_context_window(self, context: Any, context_window: Any, **kwargs: Any) -> bool:
            # Returning True makes the engine collapse the window and measure it
            # again. That is cheap only while ``enable_tiktoken_counter`` stays
            # False, as it is today; with the tiktoken counter on, one triggered
            # call costs several full-window tokenizations. Re-evaluate this
            # processor before that flag is turned on.
            del context, kwargs
            if not getattr(self.config, "enabled", True):
                return False
            limit = int(getattr(self.config, "max_full_projections_per_ontology", 1) or 1)
            counts: Dict[str, int] = {}
            for ontology_id, _index in _iter_projection_positions(context_window):
                counts[ontology_id] = counts.get(ontology_id, 0) + 1
                if counts[ontology_id] > limit:
                    return True
            return False

        async def on_get_context_window(self, context: Any, context_window: Any, **kwargs: Any) -> Tuple[Any, Any]:
            del context, kwargs
            limit = int(getattr(self.config, "max_full_projections_per_ontology", 1) or 1)
            try:
                collapsed = _collapse_window_messages(context_window, keep_per_ontology=limit)
            except Exception:  # pragma: no cover - never fail the model request
                logger.warning("Failed to collapse duplicate root projections", exc_info=True)
                return None, context_window
            if collapsed is None:
                return None, context_window
            return None, _replace_context_messages(context_window, collapsed)

        def load_state(self, state: Dict[str, Any]) -> None:
            del state

        def save_state(self) -> Dict[str, Any]:
            return {}

    _PROCESSOR_CLASS = ProjectionAwareWindowProcessor
    return _PROCESSOR_CLASS


def _iter_projection_positions(context_window: Any) -> List[Tuple[str, int]]:
    positions: List[Tuple[str, int]] = []
    for index, message in enumerate(getattr(context_window, "context_messages", None) or []):
        found = find_root_projection(getattr(message, "content", None))
        if found is not None:
            positions.append((found[0], index))
    return positions


def _collapse_window_messages(context_window: Any, *, keep_per_ontology: int) -> Optional[List[Any]]:
    """Return rewritten window messages, or ``None`` when nothing repeats."""

    messages = list(getattr(context_window, "context_messages", None) or [])
    occurrences: List[Tuple[int, str, str, str]] = []
    for index, message in enumerate(messages):
        found = find_root_projection(getattr(message, "content", None))
        if found is not None:
            occurrences.append((index, *found))
    if not occurrences:
        return None

    indices_by_ontology: Dict[str, List[int]] = {}
    for index, ontology_id, _prefix, _suffix in occurrences:
        indices_by_ontology.setdefault(ontology_id, []).append(index)
    survivors = {
        index
        for indices in indices_by_ontology.values()
        for index in indices[-keep_per_ontology:]
    }
    if len(survivors) == len(occurrences):
        return None

    for index, ontology_id, prefix, suffix in occurrences:
        if index in survivors:
            continue
        stub = build_collapsed_root_projection_stub(ontology_id=ontology_id)
        messages[index] = _with_content(messages[index], "".join((prefix, stub, suffix)))
    return messages


def _with_content(message: Any, content: str) -> Any:
    """Copy one message with new content, leaving the original untouched."""

    model_copy = getattr(message, "model_copy", None)
    if callable(model_copy):
        return model_copy(update={"content": content})
    clone = copy_module.copy(message)
    try:
        clone.content = content
    except AttributeError:  # pragma: no cover - exotic message implementations
        return message
    return clone


def _replace_context_messages(context_window: Any, messages: List[Any]) -> Any:
    model_copy = getattr(context_window, "model_copy", None)
    if callable(model_copy):
        return model_copy(update={"context_messages": messages})
    context_window.context_messages = messages
    return context_window
