# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Collapse repeated root projections in rehydrated conversation history.

The in-turn ledger stops a projection from being emitted twice inside one
turn, but it cannot help a session that already persisted several copies:
``execution_store.set_llm_context`` stores the whole message list, tool
messages included, so every turn that returned the root catalog put another
full copy into the history that later turns rehydrate.

Collapsing works off the message content alone.  Sessions persisted before the
ledger existed carry no projection identity, and they are exactly the sessions
that accumulated the most copies, so content recognition is the only mechanism
that can reach them.
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from typing import Any, Dict, List, Optional, Tuple

from ontology.ontologies import (
    SELECTED_ONTOLOGY_CONTEXT_END,
    SELECTED_ONTOLOGY_CONTEXT_START,
)
from ontology.root_projection import (
    build_collapsed_root_projection_stub,
    looks_like_root_projection,
    root_projection_ontology_id,
)


def collapse_duplicate_root_projections(
    messages: List[Dict[str, Any]],
    *,
    ontology_ids_in_current_query: Iterable[str] = (),
) -> List[Dict[str, Any]]:
    """Leave at most one copy of each ontology's root catalog in history.

    The newest copy survives, because it is the one the sliding window is most
    likely to keep and the one that reflects the package as it stands now.
    ``ontology_ids_in_current_query`` names the ontologies whose catalog the
    current request already carries; for those every historical copy goes,
    since the model is about to be handed a fresher one anyway.
    """

    if not messages:
        return messages
    already_injected = {
        str(ontology_id or "").strip()
        for ontology_id in ontology_ids_in_current_query
        if str(ontology_id or "").strip()
    }

    occurrences: List[Tuple[int, str, str, str]] = []
    for index, message in enumerate(messages):
        if not isinstance(message, Mapping):
            continue
        found = find_root_projection(message.get("content"))
        if found is None:
            continue
        occurrences.append((index, *found))
    if not occurrences:
        return messages

    survivors = {
        index
        for ontology_id, index in _last_index_per_ontology(occurrences).items()
        if ontology_id not in already_injected
    }
    if len(survivors) == len(occurrences):
        return messages

    collapsed = list(messages)
    for index, ontology_id, prefix, suffix in occurrences:
        if index in survivors:
            continue
        stub = build_collapsed_root_projection_stub(ontology_id=ontology_id)
        collapsed[index] = {**dict(messages[index]), "content": "".join((prefix, stub, suffix))}
    return collapsed


def _last_index_per_ontology(
    occurrences: Iterable[Tuple[int, str, str, str]],
) -> Dict[str, int]:
    last: Dict[str, int] = {}
    for index, ontology_id, _prefix, _suffix in occurrences:
        last[ontology_id] = index
    return last


def find_root_projection(content: Any) -> Optional[Tuple[str, str, str]]:
    """Locate a root projection inside one message.

    Returns the ontology id plus the text surrounding the projection, so the
    caller can swap the projection out without disturbing anything else the
    message says.  Two shapes carry a projection: an ``ontology_context``
    result, whose whole content is the catalog, and a persisted query that
    still has the injected ``<Selected-Ontology>`` block attached.
    """

    if not isinstance(content, str) or not content:
        return None
    start = content.find(SELECTED_ONTOLOGY_CONTEXT_START)
    if start >= 0:
        body_start = start + len(SELECTED_ONTOLOGY_CONTEXT_START)
        end = content.find(SELECTED_ONTOLOGY_CONTEXT_END, body_start)
        if end < 0:
            return None
        body = content[body_start:end].strip("\n")
        if not looks_like_root_projection(body):
            return None
        tail_start = end + len(SELECTED_ONTOLOGY_CONTEXT_END)
        return (
            root_projection_ontology_id(body),
            content[:start],
            content[tail_start:],
        )
    if looks_like_root_projection(content):
        return root_projection_ontology_id(content), "", ""
    return None
