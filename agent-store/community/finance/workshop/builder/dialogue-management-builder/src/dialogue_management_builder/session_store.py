"""本机单活会话库：状态与命令回执在同一 SQLite 事务提交。"""

from __future__ import annotations

from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3

from .session_models import DialogueSession, SessionConflict


def request_digest(expected_revision: int, utterance: str) -> str:
    data = json.dumps([expected_revision, utterance], ensure_ascii=False)
    return hashlib.sha256(data.encode()).hexdigest()


class SessionStore:
    def __init__(self, path: Path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with closing(self._connect()) as db, db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY, revision INTEGER NOT NULL, payload TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS operations (
                    session_id TEXT, operation_id TEXT, digest TEXT NOT NULL,
                    response TEXT NOT NULL, PRIMARY KEY(session_id, operation_id));
            """)

    def _connect(self):
        return sqlite3.connect(self.path, timeout=5)

    def create(self, session: DialogueSession) -> None:
        with closing(self._connect()) as db, db:
            db.execute(
                "INSERT INTO sessions VALUES (?,?,?)",
                (session.session_id, session.revision, session.model_dump_json()),
            )

    def get(self, session_id: str) -> DialogueSession:
        with closing(self._connect()) as db:
            row = db.execute(
                "SELECT payload FROM sessions WHERE id=?", (session_id,)
            ).fetchone()
        if row is None:
            raise KeyError("session-not-found")
        return DialogueSession.model_validate_json(row[0])

    def list(self) -> list[dict]:
        with closing(self._connect()) as db:
            rows = db.execute(
                "SELECT payload FROM sessions ORDER BY rowid DESC LIMIT 100"
            ).fetchall()
        return [json.loads(row[0]) for row in rows]

    def replay(self, session_id: str, operation_id: str, digest: str) -> dict | None:
        with closing(self._connect()) as db:
            row = db.execute(
                "SELECT digest,response FROM operations WHERE session_id=? AND operation_id=?",
                (session_id, operation_id),
            ).fetchone()
        if row is None:
            return None
        if row[0] != digest:
            raise SessionConflict("operation-input-conflict")
        return json.loads(row[1])

    def commit(
        self, session: DialogueSession, expected: int, operation_id: str, digest: str
    ) -> dict:
        if session.revision != expected + 1:
            raise SessionConflict("invalid-next-revision")
        response = session.model_dump(mode="json")
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            count = db.execute(
                "UPDATE sessions SET revision=?,payload=? WHERE id=? AND revision=?",
                (
                    session.revision,
                    session.model_dump_json(),
                    session.session_id,
                    expected,
                ),
            ).rowcount
            if count != 1:
                raise SessionConflict("stale-revision")
            db.execute(
                "INSERT INTO operations VALUES (?,?,?,?)",
                (
                    session.session_id,
                    operation_id,
                    digest,
                    json.dumps(response, ensure_ascii=False),
                ),
            )
        return response
