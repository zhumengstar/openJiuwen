from datetime import datetime, timezone

from agent_runtime.ports.state_store import StateRecord, StateStorePort


class MemoryStateStore:
    """`StateStorePort` 的进程内实现；不是 a2a-sdk 的 TaskStore。"""

    def __init__(self):
        self._items: dict[tuple[str, str], StateRecord] = {}

    async def write(
        self,
        namespace: str,
        key: str,
        value: dict,
        ttl_seconds: int | None = None,
        metadata: dict | None = None,
    ) -> None:
        item_key = (namespace, key)
        previous = self._items.get(item_key)
        version = previous.version + 1 if previous else 1
        now = datetime.now(timezone.utc)
        self._items[item_key] = StateRecord(
            namespace=namespace,
            key=key,
            value=dict(value),
            version=version,
            ttl_seconds=ttl_seconds,
            metadata=dict(metadata or {}),
            created_at=previous.created_at if previous else now,
            updated_at=now,
        )

    async def read(self, namespace: str, key: str) -> StateRecord | None:
        return self._items.get((namespace, key))

    async def remove(self, namespace: str, key: str) -> None:
        self._items.pop((namespace, key), None)


from agent_runtime.bootstrap.contract_check import require

require(MemoryStateStore(), StateStorePort, param="state_store")
