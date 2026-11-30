"""Agent 会话元数据与消息镜像（MySQL）。推理记忆由 OpenJiuwen Checkpointer 负责。"""

from __future__ import annotations

import logging
import os
import uuid
from datetime import datetime, timezone
from typing import Any

import pymysql

logger = logging.getLogger(__name__)


def _require_demo_db_write():
    """仅允许本地演示库写操作。"""
    if (os.getenv("BOND_ALLOW_DEMO_DB_WRITE") or "").strip() not in ("1", "true", "TRUE", "yes"):
        raise RuntimeError("拒绝写库：请设置 BOND_ALLOW_DEMO_DB_WRITE=1，并确认 DB_* 仅指向本地 dryrun/演示库。")


def _db_config() -> dict[str, Any]:
    return {
        "host": (os.getenv("DB_HOST") or "").strip() or "127.0.0.1",
        "port": int(os.getenv("DB_PORT") or "3306"),
        "user": (os.getenv("DB_USER") or "").strip(),
        "password": os.getenv("DB_PASSWORD") or "",
        "database": (os.getenv("DB_NAME") or "").strip() or "bond_assistant_db",
        "charset": (os.getenv("DB_CHARSET") or "utf8mb4").strip() or "utf8mb4",
    }


def get_connection():
    cfg = _db_config()
    if not cfg["user"]:
        return None
    try:
        charset = cfg["charset"]
        return pymysql.connect(
            host=cfg["host"],
            port=cfg["port"],
            user=cfg["user"],
            password=cfg["password"],
            database=cfg["database"],
            charset=charset,
            autocommit=False,
            init_command=("SET NAMES %s" % charset),
        )
    except Exception:
        return None


def _now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")


def new_conv_id() -> str:
    return "c_" + uuid.uuid4().hex[:16]


def list_conversations(owner: str, limit: int = 100) -> list[dict[str, Any]]:
    conn = get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT id, owner, title, created_at, updated_at
                FROM agent_conversation
                WHERE owner = %s
                ORDER BY updated_at DESC
                LIMIT %s
                """,
                (owner, max(1, min(int(limit), 500))),
            )
            rows = cur.fetchall() or []
        out = []
        for r in rows:
            item = dict(r)
            for k in ("created_at", "updated_at"):
                if item.get(k) is not None:
                    item[k] = str(item[k])
            out.append(item)
        return out
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def create_conversation(owner: str, title: str = "新对话", conv_id: str | None = None) -> dict[str, Any] | None:
    cid = (conv_id or "").strip() or new_conv_id()
    title = (title or "新对话").strip()[:200] or "新对话"
    owner = (owner or "admin").strip() or "admin"
    conn = get_connection()
    if not conn:
        return None
    try:
        ts = _now()
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            _require_demo_db_write()
            cur.execute(
                """
                INSERT INTO agent_conversation (id, owner, title, created_at, updated_at)
                VALUES (%s, %s, %s, %s, %s)
                """,
                (cid, owner, title, ts, ts),
            )
            conn.commit()
        return {"id": cid, "owner": owner, "title": title, "created_at": ts, "updated_at": ts}
    except Exception:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return None
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def ensure_conversation(owner: str, conv_id: str, title: str | None = None) -> bool:
    """若不存在则创建；已存在则触碰 updated_at（可选更新仍为「新对话」的标题）。"""
    cid = (conv_id or "").strip()
    if not cid:
        return False
    owner = (owner or "admin").strip() or "admin"
    conn = get_connection()
    if not conn:
        return False
    try:
        ts = _now()
        hint = (title or "").strip()[:200] if title else ""
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute("SELECT id, title FROM agent_conversation WHERE id = %s", (cid,))
            row = cur.fetchone()
            if row:
                _require_demo_db_write()
                cur.execute(
                    "UPDATE agent_conversation SET updated_at = %s WHERE id = %s",
                    (ts, cid),
                )
                if hint and (row[1] or "") in ("新对话", ""):
                    _require_demo_db_write()
                    cur.execute(
                        "UPDATE agent_conversation SET title = %s WHERE id = %s",
                        (hint, cid),
                    )
            else:
                _require_demo_db_write()
                cur.execute(
                    """
                    INSERT INTO agent_conversation (id, owner, title, created_at, updated_at)
                    VALUES (%s, %s, %s, %s, %s)
                    """,
                    (cid, owner, hint or "新对话", ts, ts),
                )
            conn.commit()
        return True
    except Exception:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def rename_conversation(owner: str, conv_id: str, title: str) -> bool:
    title = (title or "").strip()[:200]
    if not title:
        return False
    conn = get_connection()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute(
                """
                UPDATE agent_conversation
                SET title = %s, updated_at = %s
                WHERE id = %s AND owner = %s
                """,
                (title, _now(), conv_id, owner),
            )
            ok = cur.rowcount > 0
            conn.commit()
        return ok
    except Exception:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def delete_conversation(owner: str, conv_id: str) -> bool:
    conn = get_connection()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute(
                "DELETE FROM agent_conversation WHERE id = %s AND owner = %s",
                (conv_id, owner),
            )
            ok = cur.rowcount > 0
            conn.commit()
        return ok
    except Exception:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def list_messages(owner: str, conv_id: str, limit: int = 500) -> list[dict[str, Any]]:
    conn = get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                "SELECT id FROM agent_conversation WHERE id = %s AND owner = %s",
                (conv_id, owner),
            )
            if not cur.fetchone():
                return []
            cur.execute(
                """
                SELECT id, conv_id, role, content, created_at
                FROM agent_message
                WHERE conv_id = %s
                ORDER BY id ASC
                LIMIT %s
                """,
                (conv_id, max(1, min(int(limit), 2000))),
            )
            rows = cur.fetchall() or []
        out = []
        for r in rows:
            item = dict(r)
            if item.get("created_at") is not None:
                item["created_at"] = str(item["created_at"])
            out.append(item)
        return out
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def append_message(conv_id: str, role: str, content: str, owner: str | None = None) -> bool:
    cid = (conv_id or "").strip()
    role = (role or "").strip().lower()
    if role not in ("user", "assistant", "system"):
        return False
    text = content if content is not None else ""
    if not cid:
        return False
    if owner:
        ensure_conversation(owner, cid)
    conn = get_connection()
    if not conn:
        return False
    try:
        ts = _now()
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute(
                """
                INSERT INTO agent_message (conv_id, role, content, created_at)
                VALUES (%s, %s, %s, %s)
                """,
                (cid, role, text, ts),
            )
            _require_demo_db_write()
            cur.execute(
                "UPDATE agent_conversation SET updated_at = %s WHERE id = %s",
                (ts, cid),
            )
            # 首条用户消息自动标题
            if role == "user":
                cur.execute(
                    "SELECT title FROM agent_conversation WHERE id = %s",
                    (cid,),
                )
                row = cur.fetchone()
                if row and (row[0] or "") in ("新对话", ""):
                    hint = "".join(str(text).split())[:20] or "新对话"
                    _require_demo_db_write()
                    cur.execute(
                        "UPDATE agent_conversation SET title = %s WHERE id = %s",
                        (hint, cid),
                    )
            conn.commit()
        return True
    except Exception:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
