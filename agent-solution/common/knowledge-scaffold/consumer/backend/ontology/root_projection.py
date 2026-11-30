# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Single rendering and identity surface for the ontology root projection.

The ontology root catalog reaches the model through more than one path: it is
appended to the current query for the selected ontology, and it is returned by
``ontology_context(resource='root')``.  Those paths used to render the same
package through two separate code paths that did not agree byte-for-byte, so
the same knowledge could enter the context several times without any layer
being able to notice the repetition.

Everything here exists to make that repetition observable:

* :func:`render_root_projection` is the only renderer, so every path emits
  identical bytes for the same package.
* :func:`build_root_projection_key` turns one emission into a stable identity
  the read-document ledger can look up, which answers "does the model already
  hold this exact projection?".
* :func:`looks_like_root_projection` recognises a projection in persisted
  history that predates the identity fields, which is what lets old sessions
  be collapsed on rehydration.
"""

from __future__ import annotations

import hashlib
from collections.abc import Mapping
from pathlib import Path
from typing import Any, Dict, Optional

from ontology.hash_contract import field_h, field_s, hash_frames

#: Projection reached the model through the current-query injection.
ROOT_PROJECTION_VARIANT_QUERY_INJECTION = "current_query_injection"
#: Projection reached the model as an ``ontology_context`` text tool result.
ROOT_PROJECTION_VARIANT_TOOL_TEXT = "tool_root_text"
#: Projection reached the model as an ``ontology_context`` structured result.
ROOT_PROJECTION_VARIANT_TOOL_STRUCTURED = "tool_root_structured"

#: ``resource='root'`` ignores ``key`` on both the text and the structured
#: branch, so the resource name is the entire semantic argument surface.
ROOT_PROJECTION_SEMANTIC_ARGUMENTS = "resource=root"

#: Content markers that identify a rendered root projection.  They mirror the
#: fixed section order of ``format_root_payload_compact`` and are the only way
#: to recognise projections that were persisted before the ledger carried
#: projection identities.
_ROOT_PROJECTION_BODY_MARKERS = (
    "\noperations_catalog:",
    "\nobjects_catalog:",
    "\nrules_catalog:",
    "\nmetrics_catalog:",
)


def render_root_projection(
    *,
    ontology: Any,
    ontology_dir: Optional[Path] = None,
    workspace_id: Optional[str] = None,
    root_payload: Optional[Mapping[str, Any]] = None,
) -> str:
    """Render the model-facing root projection for one ontology package.

    ``root_payload`` lets a caller that already built the payload under a
    revision guard reuse it instead of reading the package twice; the rendered
    bytes are the same either way.
    """

    # Imported lazily: ``ontology.capabilities`` imports ``ontology.ontologies``
    # at module scope, and ``ontology.ontologies`` renders through this module.
    from ontology.capabilities import (
        BUSINESS_CHECKPOINT_TEMPLATE_KEY,
        is_business_checkpoint_available,
    )
    from ontology.ontology_catalog import (
        build_root_payload,
        format_root_payload_compact,
    )

    resolved_dir = (
        Path(ontology_dir)
        if ontology_dir is not None
        else Path(ontology.ontology_dir).resolve()
    )
    # The root context is the progressive discovery surface.  Full solver
    # input/result schemas are admitted separately by preflight/tool-card
    # loading and must not be copied into model-facing context.
    payload = (
        dict(root_payload)
        if isinstance(root_payload, Mapping)
        else build_root_payload(
            ontology=ontology,
            ontology_dir=resolved_dir,
            include_solver_catalog=False,
        )
    )
    if is_business_checkpoint_available(
        ontology.id,
        ontology_version=str(getattr(ontology, "version", "") or "").strip() or None,
        workspace_id=workspace_id,
    ):
        payload["assets_catalog"] = [BUSINESS_CHECKPOINT_TEMPLATE_KEY]
    return "\n".join(
        format_root_payload_compact(ontology_id=ontology.id, root_payload=payload)
    )


def root_projection_content_sha256(content: Any) -> str:
    """Return the ``sha256:``-prefixed digest of one rendered projection."""

    text = content if isinstance(content, str) else str(content or "")
    return "sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest()


def build_root_projection_key(
    *,
    workspace_id: Optional[str],
    ontology_id: str,
    ontology_version: Optional[str],
    content_sha256: str,
    response_format: str = "text",
    semantic_arguments: str = ROOT_PROJECTION_SEMANTIC_ARGUMENTS,
) -> Optional[str]:
    """Identify one root-projection emission.

    ``package_content_revision`` is deliberately *not* hashed in.  Both the
    query-injection path and the tool path can produce the projection, but only
    the tool path is guaranteed to have the admitted revision at hand; hashing
    a field one side may be missing would silently split the identity in two
    and defeat the whole mechanism.  ``content_sha256`` already changes
    whenever the package bytes change, so it is the stronger discriminator,
    and the revision is recorded next to the entry for traceability instead.
    """

    digest = str(content_sha256 or "").removeprefix("sha256:").strip().lower()
    if len(digest) != 64:
        return None
    ontology = str(ontology_id or "").strip()
    if not ontology:
        return None
    return "sha256:" + hash_frames(
        "root_projection/v1",
        [
            field_s("workspace_id", str(workspace_id or "")),
            field_s("ontology_id", ontology),
            field_s("ontology_version", str(ontology_version or "")),
            field_s("response_format", str(response_format or "text")),
            field_s("semantic_arguments", str(semantic_arguments or "")),
            field_h("content_sha256", digest),
        ],
    )


def build_root_projection_identity(
    *,
    content: str,
    workspace_id: Optional[str],
    ontology_id: str,
    ontology_version: Optional[str],
    projection_variant: str,
    package_content_revision: Optional[str] = None,
    response_format: str = "text",
    semantic_arguments: str = ROOT_PROJECTION_SEMANTIC_ARGUMENTS,
) -> Optional[Dict[str, Any]]:
    """Build the ledger fields that describe one root-projection emission.

    Every field is namespaced under ``projection_`` so stamping an identity
    onto an existing read-document record cannot overwrite the document
    identity that record already carries.
    """

    content_sha256 = root_projection_content_sha256(content)
    projection_key = build_root_projection_key(
        workspace_id=workspace_id,
        ontology_id=ontology_id,
        ontology_version=ontology_version,
        content_sha256=content_sha256,
        response_format=response_format,
        semantic_arguments=semantic_arguments,
    )
    if not projection_key:
        return None
    return {
        "projection_key": projection_key,
        "projection_variant": str(projection_variant or ""),
        "projection_response_format": str(response_format or "text"),
        "projection_semantic_arguments": str(semantic_arguments or ""),
        "projection_ontology_id": str(ontology_id or "").strip() or None,
        "projection_ontology_version": str(ontology_version or "").strip() or None,
        "root_projection_sha256": content_sha256,
        "package_content_revision": str(package_content_revision or "") or None,
    }


def looks_like_root_projection(content: Any) -> bool:
    """Recognise a rendered root projection from its content alone.

    Persisted sessions created before the projection ledger existed carry no
    identity fields, so cross-turn collapsing has nothing but the bytes to go
    on.  The shape checked here is fixed by ``format_root_payload_compact``:
    an ``id:`` line, an ``ontology:`` line, then the catalog sections.
    """

    text = content if isinstance(content, str) else ""
    if not text.startswith("id: "):
        return False
    lines = text.split("\n", 2)
    if len(lines) < 2 or not lines[1].startswith("ontology: "):
        return False
    return all(marker in text for marker in _ROOT_PROJECTION_BODY_MARKERS)


def build_root_projection_receipt(
    *,
    ontology_id: str,
    projection_key: str,
    first_seen_variant: str,
) -> str:
    """Replace a duplicate projection with a pointer to the copy in context."""

    origin = {
        ROOT_PROJECTION_VARIANT_QUERY_INJECTION: "the ontology context attached to the current request",
        ROOT_PROJECTION_VARIANT_TOOL_TEXT: "an earlier ontology_context(resource='root') result",
        ROOT_PROJECTION_VARIANT_TOOL_STRUCTURED: "an earlier structured ontology_context result",
    }.get(str(first_seen_variant or ""), "an earlier message in this conversation")
    return "\n".join(
        (
            "ontology_root_projection: already_in_context",
            "ontology_id: {}".format(str(ontology_id or "").strip()),
            "projection_key: {}".format(str(projection_key or "")),
            "source: {}".format(origin),
            (
                "The full root catalog for this ontology is already available above."
                " Reuse it and do not request resource='root' for this ontology again."
            ),
        )
    )


def build_collapsed_root_projection_stub(*, ontology_id: str) -> str:
    """Replace a superseded historical projection copy with a stub.

    The wording stays true even when the package changed mid-session: the
    surviving copy is always the newer one, so it is the current catalog
    whether or not its bytes differ from the copy removed here.
    """

    return "\n".join(
        (
            "ontology_root_projection: collapsed_duplicate",
            "ontology_id: {}".format(str(ontology_id or "").strip()),
            (
                "The current root catalog for this ontology is available later in this"
                " conversation; this earlier copy was removed to keep the context small."
            ),
        )
    )


def root_projection_ontology_id(content: Any) -> str:
    """Return the ontology id declared on a rendered projection's first line."""

    text = content if isinstance(content, str) else ""
    first_line = text.split("\n", 1)[0]
    id_prefix = "id: "
    if not first_line.startswith(id_prefix):
        return ""
    return first_line.removeprefix(id_prefix).strip()
