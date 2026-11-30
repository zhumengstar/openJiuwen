"""Content-source snapshot adapters and atomic synchronization."""

from .coordinator import ContentSyncCoordinator
from .ledger import InMemoryContentSyncLedger, SQLiteContentSyncLedger
from .internal_news import (
    InternalNewsContentSource,
    InternalNewsPage,
    InternalNewsPageProvider,
    InternalNewsRecord,
)
from .markdown import MarkdownContentSource
from .models import (
    ContentRecordStatus,
    ContentSourceRecord,
    ContentSourceSnapshot,
    LedgerEntry,
    LedgerState,
    SourceSyncReceipt,
)
from .ports import ContentSnapshotProvider, ContentSyncLedger

__all__ = [
    "ContentRecordStatus",
    "ContentSnapshotProvider",
    "ContentSourceRecord",
    "ContentSourceSnapshot",
    "ContentSyncCoordinator",
    "ContentSyncLedger",
    "InMemoryContentSyncLedger",
    "InternalNewsContentSource",
    "InternalNewsPage",
    "InternalNewsPageProvider",
    "InternalNewsRecord",
    "LedgerEntry",
    "LedgerState",
    "MarkdownContentSource",
    "SQLiteContentSyncLedger",
    "SourceSyncReceipt",
]
