"""持久化 Checkpointer 接线与 Agent Session 状态存储。

- 通过 openjiuwen ``CheckpointerFactory`` 创建持久化 Checkpointer（SQLite 为 L2 选型），
  存储于持久化状态根目录下本 Agent 的独立子目录，与其它 Agent 的 Checkpoint 相互隔离；
- 正式运行禁止 ``in_memory``：默认启动报错，显式 ``allow_in_memory`` 时告警；
- 空壳业务实例的 Session State（小型结构化状态 + 工作区相对路径）经同一目录下的
  openjiuwen KV 存储持久化，重启后按 Builder Session 关联恢复；恢复失败显式报错，
  不静默创建空上下文伪装恢复成功。

API 形状已按 ``openjiuwen==0.1.16`` site-packages 源码核验：
``CheckpointerFactory.create(CheckpointerConfig(type=..., conf=...))``、
``DbBasedKVStore(AsyncEngine)`` 的 set/get/delete/get_by_prefix/batch_delete。
"""

from __future__ import annotations

import json
import warnings
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ErrorDetail, sanitize_public_text

from evaluation_agent.config import EvaluationDeploymentConfig

_SESSION_KEY_PREFIX = "evaluation:session:"
_SQLITE_DB_FILENAME = "checkpointer.db"


class CheckpointerConfigError(ValueError):
    """Checkpointer 配置不被允许（如正式运行使用 in_memory）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


class SessionRecoveryError(RuntimeError):
    """Agent Session 恢复失败；显式报错，不伪装成恢复成功。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


def session_state_dir(config: EvaluationDeploymentConfig) -> Path:
    """本 Agent 的独立存储目录（持久化状态根目录下的专属子目录）。"""
    return Path(config.persistence.state_root) / config.state_dir_name


async def create_checkpointer(config: EvaluationDeploymentConfig):
    """创建本 Agent 的 openjiuwen Checkpointer。

    - ``persistence``：SQLite（或 shelve）持久化，存储于独立目录；
    - ``in_memory``：默认抛出 CheckpointerConfigError；仅当配置显式
      ``allow_in_memory: true``（限本地调试）时告警并返回内存 Checkpointer。
    """
    from openjiuwen.core.session.checkpointer.checkpointer import (
        CheckpointerConfig,
        CheckpointerFactory,
    )

    persistence = config.persistence
    if persistence.checkpointer_type == "in_memory":
        if not persistence.allow_in_memory:
            raise CheckpointerConfigError(
                ErrorDetail(
                    code="evaluation.checkpointer_in_memory",
                    message=(
                        "in_memory checkpointer is not allowed for evaluation-agent; "
                        "configure a persistence checkpointer"
                    ),
                    field="persistence.checkpointer_type",
                )
            )
        warnings.warn(
            "evaluation-agent is running with an in_memory checkpointer; agent sessions will NOT survive a restart",
            stacklevel=2,
        )
        return await CheckpointerFactory.create(CheckpointerConfig(type="in_memory", conf={}))

    state_dir = session_state_dir(config)
    state_dir.mkdir(parents=True, exist_ok=True)
    db_path = str(state_dir / _SQLITE_DB_FILENAME)
    if persistence.db_type == "shelve":
        db_path = str(state_dir / "checkpointer")
    return await CheckpointerFactory.create(
        CheckpointerConfig(
            type="persistence",
            conf={"db_type": persistence.db_type, "db_path": db_path},
        )
    )


class SessionStateStore:
    """Agent Session 小型结构化状态的持久化存储。

    与持久化 Checkpointer 共用本 Agent 的独立存储目录与 SQLite 文件（同一
    openjiuwen KV 存储机制），key 使用 ``evaluation:session:`` 前缀，不读取
    其它 Agent 的 Checkpoint。只保存小型结构化状态与工作区相对路径。
    """

    def __init__(self, kv_store: Any) -> None:
        self._kv = kv_store

    @classmethod
    def for_config(cls, config: EvaluationDeploymentConfig) -> SessionStateStore:
        from openjiuwen.core.foundation.store import DbBasedKVStore
        from sqlalchemy.ext.asyncio import create_async_engine

        state_dir = session_state_dir(config)
        state_dir.mkdir(parents=True, exist_ok=True)
        db_path = state_dir / _SQLITE_DB_FILENAME
        engine = create_async_engine(
            f"sqlite+aiosqlite:///{db_path}",
            connect_args={"timeout": 30},
        )
        return cls(DbBasedKVStore(engine))

    @staticmethod
    def _key(session_id: str) -> str:
        return f"{_SESSION_KEY_PREFIX}{session_id}"

    async def ping(self) -> None:
        """持久化依赖探活；不可用时抛出异常（供就绪判定聚合）。"""
        await self._kv.get_by_prefix(_SESSION_KEY_PREFIX)

    async def save(self, session_id: str, state: dict[str, Any]) -> None:
        await self._kv.set(
            self._key(session_id),
            json.dumps(state, ensure_ascii=False),
        )

    async def load(self, session_id: str) -> dict[str, Any] | None:
        """读取已持久化的 Session State；不存在返回 None，损坏抛 SessionRecoveryError。"""
        raw = await self._kv.get(self._key(session_id))
        if raw is None:
            return None
        if isinstance(raw, bytes):
            raw = raw.decode("utf-8", errors="replace")
        try:
            state = json.loads(raw)
        except (json.JSONDecodeError, TypeError) as exc:
            raise SessionRecoveryError(
                ErrorDetail(
                    code="evaluation.session_recovery_failed",
                    message="persisted agent session state is corrupted",
                    field="session_id",
                )
            ) from exc
        if not isinstance(state, dict):
            raise SessionRecoveryError(
                ErrorDetail(
                    code="evaluation.session_recovery_failed",
                    message="persisted agent session state has an unexpected shape",
                    field="session_id",
                )
            )
        return state

    async def delete(self, session_id: str) -> None:
        """清理本 Agent 的 Session State；对已不存在的 Session 幂等。"""
        await self._kv.delete(self._key(session_id))

    async def restore_or_raise(self, session_id: str) -> dict[str, Any]:
        """按 Builder Session 关联恢复；缺失或损坏均显式报错，不伪装成功。"""
        try:
            state = await self.load(session_id)
        except SessionRecoveryError:
            raise
        except Exception as exc:  # 存储层故障也是显式恢复失败
            raise SessionRecoveryError(
                ErrorDetail(
                    code="evaluation.session_recovery_failed",
                    message=sanitize_public_text(f"agent session recovery failed: {type(exc).__name__}"),
                    field="session_id",
                )
            ) from exc
        if state is None:
            raise SessionRecoveryError(
                ErrorDetail(
                    code="evaluation.session_not_found",
                    message="no persisted agent session state for this builder session",
                    field="session_id",
                )
            )
        return state
