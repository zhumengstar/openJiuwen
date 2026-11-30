"""持久化 Checkpointer 接线与 Agent Session 状态存储。

- 通过 openjiuwen ``CheckpointerFactory`` 创建持久化 Checkpointer（SQLite 为 L2 选型），
  存储于持久化状态根目录下本 Agent 的独立子目录，与其它 Agent 的 Checkpoint 相互隔离；
- 正式运行禁止 ``in_memory``：默认启动报错，显式 ``allow_in_memory`` 时告警；
- Agent Session State（FEAT-002 全量模型，小型结构化状态 + 工作区相对路径）经同一
  目录下的 openjiuwen KV 存储持久化，重启后按 Builder Session 关联恢复；恢复失败
  显式报错，不静默创建空上下文伪装恢复成功。

恢复校验（FEAT-002 / T003）：

- 写入必经 ``enforce_state_discipline`` 统一纪律入口（白名单、脱敏规整、体积上限）；
- 读取时校验 ``schema_version`` 与全量模型：版本不兼容、字段校验失败或 JSON 损坏
  均抛 ``SessionRecoveryError``，不 fallback 空状态；
- FEAT-001 占位 ``turns`` 格式（无 ``schema_version``）经显式一次性迁移读取：
  turns 计数并入摘要记录、artifacts 迁移为工作区相对产物引用、last_query 迁入
  对话历史，不静默丢数据；迁移失败同样显式报错。

API 形状已按 ``openjiuwen==0.1.16`` site-packages 源码核验：
``CheckpointerFactory.create(CheckpointerConfig(type=..., conf=...))``、
``DbBasedKVStore(AsyncEngine)`` 的 set/get/delete/get_by_prefix/batch_delete。
"""

from __future__ import annotations

import json
import warnings
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import (
    ErrorDetail,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from pydantic import ValidationError

from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.session.state import (
    SUPPORTED_SCHEMA_VERSIONS,
    CompactedSummary,
    ConversationMessage,
    SessionState,
    SessionStatus,
    enforce_state_discipline,
)

_SESSION_KEY_PREFIX = "orchestrator:session:"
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


def session_state_dir(config: OrchestratorDeploymentConfig) -> Path:
    """本 Agent 的独立存储目录（持久化状态根目录下的专属子目录）。"""
    return Path(config.persistence.state_root) / config.state_dir_name


async def create_checkpointer(config: OrchestratorDeploymentConfig):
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
                    code="orchestrator.checkpointer_in_memory",
                    message=(
                        "in_memory checkpointer is not allowed for orchestrator; configure a persistence checkpointer"
                    ),
                    field="persistence.checkpointer_type",
                )
            )
        warnings.warn(
            "orchestrator is running with an in_memory checkpointer; agent sessions will NOT survive a restart",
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


def _recovery_error(message: str, *, code: str = "orchestrator.session_recovery_failed") -> SessionRecoveryError:
    return SessionRecoveryError(ErrorDetail(code=code, message=message, field="session_id"))


def migrate_legacy_session_state(session_id: str, legacy: dict[str, Any]) -> SessionState:
    """FEAT-001 占位 ``turns`` 格式的显式一次性迁移（不静默丢数据）。

    映射：``turns`` 计数并入规则式摘要记录（covered_messages + 迁移说明）、
    ``artifacts`` 迁移为工作区相对产物引用、``last_query`` 迁入对话历史；
    其余字段取新模型默认值。占位数据形状不符（类型错误、非法路径引用等）
    时迁移失败并显式报错。
    """
    try:
        turns = legacy.get("turns", 0)
        artifacts = legacy.get("artifacts") or []
        last_query = legacy.get("last_query") or ""
        is_integer = isinstance(turns, int)
        is_boolean = isinstance(turns, bool)
        is_non_negative = is_integer and turns >= 0
        if not all((is_integer, not is_boolean, is_non_negative)):
            raise TypeError("legacy turns must be a non-negative int")
        if not isinstance(artifacts, list) or not all(isinstance(item, str) for item in artifacts):
            raise TypeError("legacy artifacts must be a list of workspace-relative paths")
        if not isinstance(last_query, str):
            raise TypeError("legacy last_query must be a string")
        history = [ConversationMessage(role="user", content=last_query)] if last_query else []
        return SessionState(
            session_id=session_id,
            status=SessionStatus.WAITING_INPUT,
            history=history,
            summary=CompactedSummary(
                covered_messages=turns,
                note=f"migrated-from-feat001-placeholder(turns={turns})",
            ),
            artifact_refs=[ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=item) for item in artifacts],
            stop_position="migrated-from-legacy",
        )
    except (TypeError, ValidationError, ValueError) as exc:
        raise _recovery_error("persisted legacy placeholder session state cannot be migrated") from exc


def parse_persisted_session(session_id: str, raw: dict[str, Any]) -> SessionState:
    """反序列化校验：版本判定、全量模型校验、占位格式显式迁移、身份绑定。

    恢复身份必须与存储 key 一致：载荷内的 ``session_id`` 与读取 key 不符时
    按损坏显式报错（不返回、不缓存错槽位的状态）。占位格式迁移以读取 key
    为身份（占位数据无身份字段）。
    """
    schema_version = raw.get("schema_version")
    if schema_version is None:
        if "turns" in raw:
            return migrate_legacy_session_state(session_id, raw)
        raise _recovery_error("persisted agent session state has an unexpected shape")
    if schema_version not in SUPPORTED_SCHEMA_VERSIONS:
        raise _recovery_error(
            "persisted agent session state has an unsupported schema version",
            code="orchestrator.session_version_unsupported",
        )
    try:
        state = SessionState.model_validate(raw)
    except ValidationError as exc:
        raise _recovery_error("persisted agent session state failed contract validation") from exc
    if state.session_id != session_id:
        raise _recovery_error(
            "persisted agent session state identity does not match the storage key",
            code="orchestrator.session_identity_mismatch",
        )
    return state


class SessionStateStore:
    """Agent Session 小型结构化状态的持久化存储。

    与持久化 Checkpointer 共用本 Agent 的独立存储目录与 SQLite 文件（同一
    openjiuwen KV 存储机制），key 使用 ``orchestrator:session:`` 前缀，不读取
    其它 Agent 的 Checkpoint。写入必经统一纪律入口（白名单、脱敏规整、体积
    上限），且读写两侧强制身份绑定（key == ``state.session_id``，不一致显式
    报错）；读取经全量模型校验/显式迁移，损坏或版本不兼容显式报错。
    """

    def __init__(self, kv_store: Any) -> None:
        self._kv = kv_store

    @classmethod
    def for_config(cls, config: OrchestratorDeploymentConfig) -> SessionStateStore:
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

    async def save(self, session_id: str, state: SessionState) -> SessionState:
        """持久化 Session State；返回经统一纪律入口规范化后的唯一有效状态。

        - 身份绑定：``state.session_id`` 与存储 key 不一致时按损坏显式抛
          ``SessionRecoveryError``，不写入；
        - 纪律：必经统一纪律入口（白名单、脱敏规整、体积上限）；
        - 内存/持久化一致：调用方必须以返回的规范化模型替换内存缓存——
          规范化（脱敏/截断）后的对象是后续唯一有效状态，原始对象不得再使用。
        """
        if state.session_id != session_id:
            raise _recovery_error(
                "session state identity does not match the storage key; refusing to save",
                code="orchestrator.session_identity_mismatch",
            )
        disciplined = enforce_state_discipline(state)
        await self._kv.set(
            self._key(session_id),
            json.dumps(disciplined.to_persisted_dict(), ensure_ascii=False),
        )
        return disciplined

    async def load(self, session_id: str) -> SessionState | None:
        """读取已持久化的 Session State；不存在返回 None。

        损坏、字段校验失败或版本不兼容抛 ``SessionRecoveryError``；FEAT-001
        占位 ``turns`` 格式经显式一次性迁移读取。
        """
        raw = await self._kv.get(self._key(session_id))
        if raw is None:
            return None
        if isinstance(raw, bytes):
            raw = raw.decode("utf-8", errors="replace")
        try:
            state = json.loads(raw)
        except (json.JSONDecodeError, TypeError) as exc:
            raise _recovery_error("persisted agent session state is corrupted") from exc
        if not isinstance(state, dict):
            raise _recovery_error("persisted agent session state has an unexpected shape")
        return parse_persisted_session(session_id, state)

    async def delete(self, session_id: str) -> None:
        """清理本 Agent 的 Session State；对已不存在的 Session 幂等。"""
        await self._kv.delete(self._key(session_id))

    async def restore_or_raise(self, session_id: str) -> SessionState:
        """按 Builder Session 关联恢复；缺失或损坏均显式报错，不伪装成功。"""
        try:
            state = await self.load(session_id)
        except SessionRecoveryError:
            raise
        except Exception as exc:  # 存储层故障也是显式恢复失败
            raise _recovery_error(sanitize_public_text(f"agent session recovery failed: {type(exc).__name__}")) from exc
        if state is None:
            raise _recovery_error(
                "no persisted agent session state for this builder session",
                code="orchestrator.session_not_found",
            )
        return state
