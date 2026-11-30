# coding: utf-8

"""数据库状态存储：把状态记录落在一张表上，版本随更新自增。

## 写入的两条路径

先插入；主键冲突则转更新。**冲突的判定靠异常类型，不靠先查后写**——
先查后写在并发下有窗口，两个写者都会查到「不存在」然后都去插入。

**捕获的异常类型可注入**：默认认数据库驱动的完整性错误。
存量此处曾是宽泛捕获，后收窄为完整性错误并在更新前补了「记录不存在」的显式失败；
本实现对齐存量当前行为——宽泛捕获会把连接错误也当成主键冲突，
转而去更新一条根本不存在的记录。
"""
from __future__ import annotations

import logging
from datetime import datetime, timedelta
from typing import Any, Optional

from agent_runtime.adapters.outbound.state_db.payload import normalize_payload
from agent_runtime.ports.db_handler import DbHandlerPort, RowLike
from agent_runtime.ports.state_store import StateRecord

_logger = logging.getLogger(__name__)

#: 表的默认名，与存量一致。
DEFAULT_TABLE = "runtime_kv_state"


def _default_conflict_errors() -> tuple[type[BaseException], ...]:
    """默认的冲突异常类型：数据库驱动的完整性错误。

    **惰性导入**：没装数据库驱动的环境（纯契约档判据）不该因为导入失败起不来。
    取不到时返回空元组——那时任何异常都不当成冲突，写入直接失败，
    而不是悄悄转成更新。
    """
    try:
        from sqlalchemy.exc import IntegrityError  # noqa: PLC0415
    except Exception:
        return ()
    return (IntegrityError,)


class DbStateStore:
    """状态存储的数据库实现。"""

    def __init__(
        self,
        db_handler: DbHandlerPort,
        *,
        table_name: str = DEFAULT_TABLE,
        conflict_errors: Optional[tuple[type[BaseException], ...]] = None,
    ) -> None:
        self._db = db_handler
        self._table = table_name
        self._conflicts = (
            _default_conflict_errors() if conflict_errors is None else conflict_errors
        )

    @staticmethod
    def _filters(namespace: str, key: str) -> dict[str, Any]:
        return {"state_domain": namespace, "state_key": key}

    @staticmethod
    def _to_record(row: RowLike) -> StateRecord:
        """行 → 记录。过期时刻换算成剩余秒数，已过期的记为零而非负数。"""
        # **保留非协议行的兜底**：存量在此处同样兜了一层，
        # 有的驱动返回的是映射而非带 `to_dict` 的对象。
        to_dict = getattr(row, "to_dict", None)
        data: dict[str, Any] = to_dict() if callable(to_dict) else dict(row)  # type: ignore[call-overload]
        ttl_seconds: Optional[int] = None
        expire_at = data.get("expire_at")
        if isinstance(expire_at, datetime):
            ttl_seconds = max(int((expire_at - datetime.utcnow()).total_seconds()), 0)
        return StateRecord(
            namespace=str(data.get("state_domain") or ""),
            key=str(data.get("state_key") or ""),
            value=normalize_payload(data.get("payload")),
            version=int(data.get("version") or 1),
            ttl_seconds=ttl_seconds,
            metadata=data.get("state_metadata"),
            updated_at=data.get("updated_at"),
        )

    async def write(
        self,
        namespace: str,
        key: str,
        value: dict[str, Any],
        ttl_seconds: Optional[int] = None,
        metadata: Optional[dict[str, Any]] = None,
    ) -> None:
        now = datetime.utcnow()
        expire_at = now + timedelta(seconds=ttl_seconds) if ttl_seconds else None
        filters = self._filters(namespace, key)

        # **先查后写，冲突再兜底**——两层缺一不可。
        #
        # 只靠「create 撞冲突再转更新」时，upsert 语义**依赖驱动抛出的异常类型**：
        # 我方与存量都只认 `sqlalchemy.exc.IntegrityError`，而任何在 DB 层之上
        # 包了一层的封装（把它转成 `RuntimeError`、自定义异常、或只留文案）
        # 都会让冲突逃过捕获，写入直接失败。权威用例的替身正是这一形态
        # （`conftest.py` 的 `create` 抛 `RuntimeError("IntegrityError: duplicate key")`），
        # 存量在同一替身下同样失败——**这不是与存量对齐的问题，是这条实现本身太脆**。
        #
        # 先查一次就把常规路径与异常类型解耦：记录在则直接更新，压根不进 create。
        # 但**不能只先查**：两个并发 put 会同时查到「不在」再同时 create，
        # 其中一个必然撞冲突。冲突兜底那一层因此保留。沿革见台账 NAR-0423。
        existing = await self._db.get(self._table, filters)
        if existing is None:
            try:
                await self._db.create(
                    self._table,
                    {
                        "state_domain": namespace,
                        "state_key": key,
                        "payload": value,
                        "version": 1,
                        "state_metadata": metadata,
                        "updated_at": now,
                        "expire_at": expire_at,
                    },
                )
                return
            except self._conflicts as exc:  # type: ignore[misc]
                _logger.debug("插入冲突，转更新：namespace=%s key=%s err=%s", namespace, key, exc)
            existing = await self._db.get(self._table, filters)

        if existing is None:
            # 记录在「撞冲突」与「回头取」这两步之间被并发删掉了。
            #
            # **重新插入，版本回到 1**——upsert 的语义就是「有则更新、无则插入」，
            # 而此刻它确实不在。不抛 `write_failed`：要防的是「静默返回让调用方以为写成功了」，
            # 而重新插入不是静默返回，是真的写进去了。
            #
            # 版本从 1 起而不是沿用被删记录的版本：那条记录已经不存在，
            # 沿用它的版本号会让「版本单调递增」这个承诺建立在一个已被删除的对象上。
            #
            # **只重试一次**：再撞冲突说明有第三方正在高频写同一个键，
            # 那时抛出比无限重试好——调用方能看见争用，而活锁看不见。沿革见台账 NAR-0424。
            try:
                await self._db.create(
                    self._table,
                    {
                        "state_domain": namespace,
                        "state_key": key,
                        "payload": value,
                        "version": 1,
                        "state_metadata": metadata,
                        "updated_at": now,
                        "expire_at": expire_at,
                    },
                )
                return
            except self._conflicts as exc:  # type: ignore[misc]
                raise RuntimeError(
                    f"[DbStateStore] write_failed: 同一键上存在持续争用，"
                    f"插入与更新各失败一次，namespace={namespace} key={key}"
                ) from exc
        current = existing.to_dict() if hasattr(existing, "to_dict") else {}
        await self._db.update(
            self._table,
            filters,
            {
                "payload": value,
                "version": int(current.get("version") or 1) + 1,
                "state_metadata": metadata,
                "updated_at": now,
                "expire_at": expire_at,
            },
        )

    async def read(self, namespace: str, key: str) -> Optional[StateRecord]:
        row = await self._db.get(self._table, self._filters(namespace, key))
        return None if row is None else self._to_record(row)

    async def remove(self, namespace: str, key: str) -> None:
        await self._db.delete(self._table, self._filters(namespace, key))
