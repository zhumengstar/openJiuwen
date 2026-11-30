"""Production source and access boundary for Task Discovery."""

from .models import (
    AccessContext,
    AuthorizedRecordEnvelope,
    ConnectionLevel,
    ConnectorDefinition,
    FieldMapping,
    IngestionBatchResult,
    RetrievalStageReceipt,
    SourceKind,
    access_scope_id,
)
from .reference import ReferenceSnapshotAdapter
from .registry import ConnectorRegistry
from .content import (
    ContentRecordStatus,
    ContentSourceRecord,
    ContentSourceSnapshot,
    ContentSyncCoordinator,
    InMemoryContentSyncLedger,
    InternalNewsContentSource,
    InternalNewsPage,
    InternalNewsPageProvider,
    InternalNewsRecord,
    MarkdownContentSource,
    SQLiteContentSyncLedger,
    SourceSyncReceipt,
)

__all__ = [
    "AccessContext",
    "AuthorizedRecordEnvelope",
    "ConnectionLevel",
    "ContentRecordStatus",
    "ContentSourceRecord",
    "ContentSourceSnapshot",
    "ContentSyncCoordinator",
    "ConnectorDefinition",
    "ConnectorRegistry",
    "FieldMapping",
    "IngestionBatchResult",
    "InMemoryContentSyncLedger",
    "InternalNewsContentSource",
    "InternalNewsPage",
    "InternalNewsPageProvider",
    "InternalNewsRecord",
    "MarkdownContentSource",
    "ReferenceSnapshotAdapter",
    "RetrievalStageReceipt",
    "SourceKind",
    "SourceSyncReceipt",
    "SQLiteContentSyncLedger",
    "access_scope_id",
]
