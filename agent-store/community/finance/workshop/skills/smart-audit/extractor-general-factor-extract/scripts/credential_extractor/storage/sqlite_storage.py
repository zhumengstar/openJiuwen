"""SQLite Prompt 存储实现"""

import os
import sqlite3
from datetime import datetime, timezone
from typing import Any

from loguru import logger

from .base import PromptStorage


class SQLiteStorage(PromptStorage):
    """基于 SQLite 的 Prompt 存储实现"""

    CREATE_TABLE_SQL = """
    CREATE TABLE IF NOT EXISTS prompt_config (
        credential_type TEXT NOT NULL,
        version         TEXT NOT NULL DEFAULT '1.0.0',
        prompt_content  TEXT NOT NULL,
        source          TEXT NOT NULL DEFAULT 'api',
        is_active       INTEGER NOT NULL DEFAULT 0,
        created_at      TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ', 'now')),
        updated_at      TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ', 'now')),
        PRIMARY KEY (credential_type, version)
    );
    """

    def __init__(self, db_path: str):
        self.db_path = os.path.expanduser(db_path)
        os.makedirs(os.path.dirname(self.db_path), exist_ok=True)
        self.init_db()
        self._ensure_is_active_column()
        logger.info(f"SQLite Prompt 存储已初始化: {self.db_path}")

    def _ensure_is_active_column(self) -> None:
        """为已存在的数据库添加 is_active 列（迁移）"""
        conn = self._get_conn()
        try:
            columns = conn.execute("PRAGMA table_info(prompt_config)").fetchall()
            col_names = [c["name"] for c in columns]
            if "is_active" not in col_names:
                conn.execute("ALTER TABLE prompt_config ADD COLUMN is_active INTEGER NOT NULL DEFAULT 0")
                conn.commit()
                logger.info("已为数据库添加 is_active 列")
        finally:
            conn.close()

    def _get_conn(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        return conn

    def init_db(self) -> None:
        conn = self._get_conn()
        try:
            conn.execute(self.CREATE_TABLE_SQL)
            conn.commit()
        finally:
            conn.close()

    def save(
        self,
        credential_type: str,
        content: str,
        version: str = "1.0.0",
        source: str = "api",
        activate: bool = False,
    ) -> dict[str, Any]:
        now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        conn = self._get_conn()
        try:
            # 检查是否已存在
            existing = conn.execute(
                "SELECT 1 FROM prompt_config WHERE credential_type=? AND version=?",
                (credential_type, version),
            ).fetchone()

            if existing:
                conn.execute(
                    "UPDATE prompt_config SET prompt_content=?, source=?, updated_at=? "
                    "WHERE credential_type=? AND version=?",
                    (content, source, now, credential_type, version),
                )
                msg = f"已更新 Prompt: {credential_type} v{version}"
            else:
                conn.execute(
                    "INSERT INTO prompt_config "
                    "(credential_type, version, prompt_content, "
                    "source, is_active, created_at, updated_at) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    (credential_type, version, content, source, 1 if activate else 0, now, now),
                )
                msg = f"已创建 Prompt: {credential_type} v{version}"

            # 如果需要激活，先取消同类型其他版本
            if activate:
                conn.execute(
                    "UPDATE prompt_config SET is_active=0 WHERE credential_type=? AND version!=?",
                    (credential_type, version),
                )
                conn.execute(
                    "UPDATE prompt_config SET is_active=1 WHERE credential_type=? AND version=?",
                    (credential_type, version),
                )
                msg += " (已激活)"

            conn.commit()
            logger.info(msg)
            return {"success": True, "message": msg}
        except Exception as e:
            conn.rollback()
            logger.error(f"保存 Prompt 失败: {e}")
            return {"success": False, "message": str(e)}
        finally:
            conn.close()

    def load(self, credential_type: str, version: str | None = None) -> dict[str, Any] | None:
        if version:
            return self._fetch_one(credential_type, version)
        return self.get_active(credential_type) or self.get_latest(credential_type)

    def get_active(self, credential_type: str) -> dict[str, Any] | None:
        """获取激活的 Prompt"""
        conn = self._get_conn()
        try:
            row = conn.execute(
                "SELECT * FROM prompt_config WHERE credential_type=? AND is_active=1",
                (credential_type,),
            ).fetchone()
            if row:
                return dict(row)
            return None
        finally:
            conn.close()

    def get_latest(self, credential_type: str) -> dict[str, Any] | None:
        conn = self._get_conn()
        try:
            row = conn.execute(
                "SELECT * FROM prompt_config WHERE credential_type=? ORDER BY created_at DESC LIMIT 1",
                (credential_type,),
            ).fetchone()
            if row:
                return dict(row)
            return None
        finally:
            conn.close()

    def _fetch_one(self, credential_type: str, version: str) -> dict[str, Any] | None:
        conn = self._get_conn()
        try:
            row = conn.execute(
                "SELECT * FROM prompt_config WHERE credential_type=? AND version=?",
                (credential_type, version),
            ).fetchone()
            if row:
                return dict(row)
            return None
        finally:
            conn.close()

    def activate(self, credential_type: str, version: str) -> dict[str, Any]:
        """激活指定版本"""
        conn = self._get_conn()
        try:
            # 检查版本是否存在
            existing = conn.execute(
                "SELECT 1 FROM prompt_config WHERE credential_type=? AND version=?",
                (credential_type, version),
            ).fetchone()
            if not existing:
                return {"success": False, "message": f"版本 v{version} 不存在"}

            # 取消同类型其他版本
            conn.execute(
                "UPDATE prompt_config SET is_active=0 WHERE credential_type=?",
                (credential_type,),
            )
            # 激活目标版本
            now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            conn.execute(
                "UPDATE prompt_config SET is_active=1, updated_at=? WHERE credential_type=? AND version=?",
                (now, credential_type, version),
            )
            conn.commit()
            msg = f"已激活 Prompt: {credential_type} v{version}"
            logger.info(msg)
            return {"success": True, "message": msg}
        except Exception as e:
            conn.rollback()
            logger.error(f"激活 Prompt 失败: {e}")
            return {"success": False, "message": str(e)}
        finally:
            conn.close()

    def list_versions(self, credential_type: str) -> list[dict[str, Any]]:
        conn = self._get_conn()
        try:
            rows = conn.execute(
                "SELECT credential_type, version, source, is_active, created_at, updated_at, "
                "length(prompt_content) as content_length "
                "FROM prompt_config WHERE credential_type=? ORDER BY created_at DESC",
                (credential_type,),
            ).fetchall()
            return [dict(r) for r in rows]
        finally:
            conn.close()

    def list_all(self) -> list[dict[str, Any]]:
        conn = self._get_conn()
        try:
            rows = conn.execute(
                "SELECT credential_type, version, source, is_active, created_at, updated_at, "
                "length(prompt_content) as content_length "
                "FROM prompt_config ORDER BY credential_type, created_at DESC"
            ).fetchall()
            return [dict(r) for r in rows]
        finally:
            conn.close()

    def delete_version(self, credential_type: str, version: str) -> bool:
        conn = self._get_conn()
        try:
            cursor = conn.execute(
                "DELETE FROM prompt_config WHERE credential_type=? AND version=?",
                (credential_type, version),
            )
            conn.commit()
            if cursor.rowcount > 0:
                logger.info(f"已删除 Prompt: {credential_type} v{version}")
                return True
            return False
        except Exception as e:
            conn.rollback()
            logger.error(f"删除 Prompt 失败: {e}")
            return False
        finally:
            conn.close()
