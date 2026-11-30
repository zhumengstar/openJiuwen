"""Run an offline, synthetic retrieval and authorization example."""

import logging

from task_discovery_builder.source.hybrid import (
    DeterministicEmbeddingProvider, InMemorySearchProjection, RawDocument, build_chunks,
)
from task_discovery_builder.source.models import AccessContext, EvidenceLocator


def main() -> None:
    document = RawDocument(
        tenant_id="demo", connector_id="docs", source_kind="document",
        document_id="policy-1", source_version="v1", title="示例材料共享规范",
        content="示例材料对外共享前需要完成脱敏检查。",
        locator=EvidenceLocator(source_system="docs", record_id="policy-1",
                                location="synthetic/policy-1", source_version="v1"),
        observed_at="2026-10-01T00:00:00Z", allowed_principals=("demo-user",),
    )
    embedding = DeterministicEmbeddingProvider(dimension=8)
    chunks = build_chunks((document,), embedding)
    store = InMemorySearchProjection()
    if store.publish("v1", chunks).status != "published":
        raise RuntimeError("reference index publication failed")

    def access(principal: str) -> AccessContext:
        return AccessContext(tenant_id="demo", principal_id=principal, purpose="task-discovery",
                             scopes=("workcase:read",), policy_version="v1", request_id="demo")

    hits = store.keyword_search("材料 共享", access("demo-user"), 10)
    if not hits or store.resolve(chunks[0].chunk_id, access("other-user")) is not None:
        raise RuntimeError("reference retrieval or authorization check failed")
    logging.getLogger(__name__).info("授权检索命中 %d 条；未授权主体无法读取证据。", len(hits))


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    main()
