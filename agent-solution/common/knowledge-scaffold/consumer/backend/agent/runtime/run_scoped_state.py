# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Release the process-global registries keyed by a single run."""

from __future__ import annotations

import logging
from typing import Callable

logger = logging.getLogger(__name__)


def _release_steps() -> list[tuple[str, Callable[[str], None]]]:
    """
    Return the per-run release steps in teardown order.

    Imports are deferred because the observability stack, the LLM router, and
    the streaming helpers all import runtime contracts themselves; resolving
    them at call time keeps ``agent.runtime`` free of those import cycles.
    """
    from integration.observability import abandon_run_facts, clear_runtime_trace_identity
    from llm.router import clear_run_cancel_event
    from utils.streaming import clear_run_sequence

    return [
        ("run_facts", abandon_run_facts),
        ("trace_identity", clear_runtime_trace_identity),
        ("llm_cancel_event", clear_run_cancel_event),
        ("stream_sequence", clear_run_sequence),
    ]


def release_run_scoped_state(run_id: str) -> None:
    """
    Drop every process-global entry keyed by ``run_id``.

    Call this once a run has reached a terminal status and no further events can
    be emitted for it: the trace identity, the LLM cancellation event, and the
    stream sequence counter are all created lazily on first touch and are
    otherwise retained for the lifetime of the process.

    Every step is isolated and the whole call is best effort. A failing registry
    must neither strand the remaining ones nor break the run bookkeeping that
    triggered the teardown.
    """
    resolved_run_id = str(run_id or "").strip()
    if not resolved_run_id:
        return
    try:
        steps = _release_steps()
    except Exception:
        logger.warning(
            "Run-scoped state release unavailable for run %s",
            resolved_run_id,
            exc_info=True,
        )
        return
    for name, release in steps:
        try:
            release(resolved_run_id)
        except Exception:
            logger.warning(
                "Run-scoped state release step %s failed for run %s",
                name,
                resolved_run_id,
                exc_info=True,
            )
