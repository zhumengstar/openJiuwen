# -*- coding: utf-8 -*-
"""SQLite WAL 权威状态存储：Schema、审计哈希链、事务与查询。

SQLite 是案件权威状态源；Memory 仅是召回层。
"""
from __future__ import annotations

import hashlib
import json
import os
import sqlite3
import threading
import time
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_DB_PATH = Path(os.environ.get("STATE_DB", BASE_DIR / "data" / "state.db"))


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def new_id(prefix: str) -> str:
    return f"{prefix}-{uuid.uuid4().hex[:8]}"


SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS cases (
    case_id TEXT PRIMARY KEY,
    borrower TEXT NOT NULL,
    industry TEXT NOT NULL,
    region TEXT NOT NULL,
    product TEXT NOT NULL,
    amount REAL NOT NULL,
    term INTEGER NOT NULL,
    stage TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active',
    owner TEXT NOT NULL DEFAULT '信贷调查岗',
    current_version INTEGER NOT NULL DEFAULT 0,
    current_risk_level TEXT NOT NULL DEFAULT 'unknown',
    agent_recommendation TEXT NOT NULL DEFAULT '',
    summary TEXT NOT NULL DEFAULT '',
    waiting_reason TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    last_event_at TEXT
);
CREATE TABLE IF NOT EXISTS case_snapshots (
    snapshot_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    reason TEXT NOT NULL,
    risk_level TEXT NOT NULL,
    state_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE(case_id, version)
);
CREATE TABLE IF NOT EXISTS runs (
    run_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    thread_id TEXT NOT NULL,
    task_id TEXT,
    investigation_cycle_id TEXT,
    status TEXT NOT NULL,
    mode TEXT NOT NULL,
    query TEXT,
    error TEXT,
    started_at TEXT NOT NULL,
    finished_at TEXT
);
CREATE TABLE IF NOT EXISTS tasks (
    task_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    run_id TEXT,
    cycle_id TEXT,
    kind TEXT NOT NULL,
    trigger TEXT NOT NULL DEFAULT 'chat',
    query TEXT,
    status TEXT NOT NULL DEFAULT 'queued',
    progress INTEGER NOT NULL DEFAULT 0,
    current_step TEXT,
    checkpoint TEXT,
    error TEXT,
    created_at TEXT NOT NULL,
    started_at TEXT,
    finished_at TEXT,
    FOREIGN KEY(case_id) REFERENCES cases(case_id)
);
CREATE TABLE IF NOT EXISTS investigation_cycles (
    cycle_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    trigger_event_id TEXT,
    status TEXT NOT NULL DEFAULT 'open',
    summary TEXT,
    produced_version INTEGER,
    created_at TEXT NOT NULL,
    finished_at TEXT
);
CREATE TABLE IF NOT EXISTS task_events (
    event_id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL,
    case_id TEXT NOT NULL,
    cycle_id TEXT,
    run_id TEXT,
    seq INTEGER NOT NULL,
    kind TEXT NOT NULL,
    data_json TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS evidence (
    evidence_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    cycle_id TEXT NOT NULL,
    run_id TEXT,
    type TEXT NOT NULL,
    source_type TEXT NOT NULL DEFAULT 'tool',
    source_tool TEXT,
    content TEXT NOT NULL,
    data_period TEXT,
    original_source TEXT,
    material_ref TEXT,
    field_path TEXT,
    collected_by TEXT NOT NULL DEFAULT 'Case Agent',
    confidence TEXT NOT NULL DEFAULT 'medium',
    hash TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active',
    superseded_by TEXT,
    disposition_reason TEXT,
    factual_verification TEXT NOT NULL DEFAULT 'pending',
    human_acceptance TEXT NOT NULL DEFAULT 'pending',
    remark TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS anomalies (
    anomaly_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    cycle_id TEXT NOT NULL,
    evidence_ids TEXT NOT NULL DEFAULT '[]',
    severity TEXT NOT NULL DEFAULT 'medium',
    description TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'open',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS hypotheses (
    hypothesis_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    cycle_id TEXT NOT NULL,
    statement TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    verification_plan TEXT,
    supporting_ids TEXT NOT NULL DEFAULT '[]',
    opposing_ids TEXT NOT NULL DEFAULT '[]',
    formation_ids TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS findings (
    finding_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    cycle_id TEXT NOT NULL,
    hypothesis_id TEXT,
    conclusion TEXT NOT NULL,
    evidence_ids TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS investigation_plans (
    plan_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    cycle_id TEXT NOT NULL,
    title TEXT NOT NULL,
    items TEXT NOT NULL DEFAULT '[]',
    status TEXT NOT NULL DEFAULT 'active',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS risk_factors (
    factor_key TEXT NOT NULL,
    case_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    name TEXT NOT NULL,
    level TEXT NOT NULL,
    score REAL,
    confidence TEXT NOT NULL DEFAULT 'medium',
    rationale TEXT NOT NULL DEFAULT '',
    evidence_ids TEXT NOT NULL DEFAULT '[]',
    source_tool TEXT,
    PRIMARY KEY(case_id, version, factor_key)
);
CREATE TABLE IF NOT EXISTS decisions (
    decision_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    decision_type TEXT NOT NULL,
    result TEXT NOT NULL,
    rationale TEXT,
    human_actor TEXT,
    based_on_version INTEGER,
    correction_of TEXT,
    payload TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS approval_conditions (
    condition_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    category TEXT NOT NULL,
    name TEXT NOT NULL,
    field TEXT NOT NULL,
    operator TEXT NOT NULL,
    threshold TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    waiver_reason TEXT,
    waived_by TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS contracts (
    contract_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    fields_json TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'draft',
    operator TEXT,
    reason TEXT,
    created_at TEXT NOT NULL,
    UNIQUE(case_id, revision)
);
CREATE TABLE IF NOT EXISTS contract_comparisons (
    comparison_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    condition_id TEXT NOT NULL,
    contract_revision INTEGER NOT NULL,
    approval_value TEXT,
    contract_value TEXT,
    result TEXT NOT NULL,
    detail TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS disbursements (
    disbursement_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    idempotency_key TEXT UNIQUE,
    status TEXT NOT NULL,
    amount REAL,
    operator TEXT,
    remark TEXT,
    blocked_reasons TEXT,
    created_at TEXT NOT NULL,
    UNIQUE(case_id, idempotency_key)
);
CREATE TABLE IF NOT EXISTS external_events (
    event_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    type TEXT NOT NULL,
    detail TEXT NOT NULL,
    source_system TEXT NOT NULL DEFAULT '模拟事件源',
    confidence TEXT NOT NULL DEFAULT 'medium',
    occurred_at TEXT,
    received_at TEXT NOT NULL,
    dedupe_key TEXT,
    route TEXT NOT NULL DEFAULT 'pending',
    status TEXT NOT NULL DEFAULT 'received',
    investigation_task_id TEXT,
    delivered INTEGER NOT NULL DEFAULT 0,
    inbox_item_id TEXT
);
CREATE TABLE IF NOT EXISTS inbox_items (
    item_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    type TEXT NOT NULL,
    priority TEXT NOT NULL DEFAULT 'medium',
    title TEXT NOT NULL,
    detail TEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    reference_id TEXT,
    sla_hours INTEGER,
    verification_result TEXT,
    verified_by TEXT,
    verified_at TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS policy_packs (
    pack_id INTEGER PRIMARY KEY,
    version TEXT NOT NULL,
    effective_from TEXT NOT NULL,
    rules_json TEXT NOT NULL,
    note TEXT,
    operator TEXT,
    active INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS rule_hits (
    hit_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    pack_id INTEGER NOT NULL,
    rule_id TEXT NOT NULL,
    input_value TEXT,
    threshold TEXT,
    result TEXT NOT NULL,
    detail TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS policy_exceptions (
    exception_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    rule_id TEXT NOT NULL,
    reason TEXT NOT NULL,
    operator TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS playbooks (
    playbook_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    version TEXT NOT NULL,
    origin TEXT NOT NULL DEFAULT 'case_distilled',
    source_case_id TEXT,
    source_cycle_id TEXT,
    applicable TEXT NOT NULL,
    steps TEXT NOT NULL DEFAULT '[]',
    used_tools TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS playbook_applications (
    application_id TEXT PRIMARY KEY,
    playbook_id TEXT NOT NULL,
    target_case_id TEXT NOT NULL,
    source_case_id TEXT,
    decision TEXT NOT NULL,
    reason TEXT NOT NULL,
    plan_id TEXT,
    operator TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS post_loan_actions (
    action_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    type TEXT NOT NULL,
    title TEXT NOT NULL,
    owner TEXT,
    due_at TEXT,
    next_check_at TEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    source TEXT,
    assignee TEXT,
    completion_result TEXT,
    completed_by TEXT,
    completed_at TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS post_loan_plans (
    plan_item_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    subject TEXT NOT NULL,
    required_evidence TEXT,
    owner TEXT,
    deadline TEXT,
    completion_criteria TEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS reports (
    report_id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    basis TEXT NOT NULL,
    based_on_version INTEGER,
    snapshot_hash TEXT,
    markdown TEXT NOT NULL,
    operator TEXT,
    workspace TEXT,
    execution_mode TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS dashboard_dispositions (
    item_key TEXT PRIMARY KEY,
    case_id TEXT NOT NULL,
    category TEXT NOT NULL,
    title TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'open',
    operator TEXT,
    owner TEXT,
    due_at TEXT,
    close_reason TEXT,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS audit_events (
    event_id TEXT PRIMARY KEY,
    case_id TEXT,
    event_type TEXT NOT NULL,
    run_id TEXT,
    task_id TEXT,
    version_id INTEGER,
    payload TEXT NOT NULL DEFAULT '{}',
    prev_hash TEXT,
    hash TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_evidence_case ON evidence(case_id);
CREATE INDEX IF NOT EXISTS idx_tasks_case ON tasks(case_id);
CREATE INDEX IF NOT EXISTS idx_task_events_task ON task_events(task_id, seq);
CREATE INDEX IF NOT EXISTS idx_audit_case ON audit_events(case_id);
CREATE INDEX IF NOT EXISTS idx_events_case ON external_events(case_id);
"""

# R45/G14/S15/S29（FEAT-20261028-30）：秒内追加序——需要 seq 列的表。
# seq 语义：同一案件同一秒内的写入序（跨秒归零递增）。
# 老库存量行 seq=0（_init_db 幂等 ALTER 不回填）＝"跨秒或种子回填"，
# 行为与修复前完全一致；仅同秒比较中生效。
_SEQ_TABLES = (
    "evidence", "hypotheses", "findings", "rule_hits", "decisions",
    "approval_conditions", "contracts", "post_loan_actions", "audit_events",
)


class StateStore:
    """线程安全 SQLite WAL 权威状态存储。"""

    def __init__(self, db_path: Optional[Path] = None):
        self.db_path = Path(db_path or DEFAULT_DB_PATH)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._local = threading.local()
        self._init_lock = threading.Lock()
        self._seq_lock = threading.Lock()
        self._init_db()

    # -------------------------------------------------- connection
    def _conn(self) -> sqlite3.Connection:
        conn = getattr(self._local, "conn", None)
        if conn is None:
            conn = sqlite3.connect(str(self.db_path), timeout=30, check_same_thread=False)
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("PRAGMA synchronous=NORMAL")
            conn.execute("PRAGMA foreign_keys=ON")
            self._local.conn = conn
        return conn

    def connection(self) -> sqlite3.Connection:
        """当前线程连接（只读辅助用途，例如记忆镜像层建表）。"""
        return self._conn()

    def _init_db(self):
        with self._init_lock:
            conn = self._conn()
            conn.executescript(SCHEMA_SQL)
            # R13/B4（REQ-0039.7/0041.5）：reports 身份列迁移——
            # 既有库 CREATE TABLE IF NOT EXISTS 不补列，按需 ALTER（幂等）
            existing = set()
            for r in conn.execute("PRAGMA table_info(reports)").fetchall():
                existing.add(r["name"])
            for col in ("workspace", "execution_mode"):
                if col not in existing:
                    conn.execute(f"ALTER TABLE reports ADD COLUMN {col} TEXT")
            # R24/REQ0005-SOURCE-LINK：hypotheses 形成线索引用列迁移（幂等）
            hyp_cols = set()
            for r in conn.execute("PRAGMA table_info(hypotheses)").fetchall():
                hyp_cols.add(r["name"])
            if "formation_ids" not in hyp_cols:
                conn.execute(
                    "ALTER TABLE hypotheses ADD COLUMN formation_ids"
                    " TEXT NOT NULL DEFAULT '[]'")
            # R45/G14/S15/S29（FEAT-20261028-30）：秒内追加序列迁移（幂等，
            # 老库不回填——存量行 seq=0 语义即"跨秒或种子回填"，行为不变）
            for table in _SEQ_TABLES:
                cols = set()
                for r in conn.execute(
                        f"PRAGMA table_info({table})").fetchall():
                    cols.add(r["name"])
                if "seq" not in cols:
                    conn.execute(
                        f"ALTER TABLE {table} ADD COLUMN seq"
                        " INTEGER NOT NULL DEFAULT 0")
            snap_cols = set()
            for r in conn.execute(
                    "PRAGMA table_info(case_snapshots)").fetchall():
                snap_cols.add(r["name"])
            if "snap_seq" not in snap_cols:
                conn.execute(
                    "ALTER TABLE case_snapshots ADD COLUMN snap_seq"
                    " INTEGER NOT NULL DEFAULT 0")
            # R47/G14（FEAT-20261029-31）：假设行更新生效序列——
            # seq（创建归属序，投影成员判定）与 updated_seq（更新生效序，
            # 状态回退判定）分离；幂等 ALTER，老库零迁移不回填
            # （存量行 updated_seq=0 语义即"跨秒或种子回填"，同秒判定
            # 退回旧语义，跨秒路径行为不变）
            hyp_cols = set()
            for r in conn.execute("PRAGMA table_info(hypotheses)").fetchall():
                hyp_cols.add(r["name"])
            if "updated_seq" not in hyp_cols:
                conn.execute(
                    "ALTER TABLE hypotheses ADD COLUMN updated_seq"
                    " INTEGER NOT NULL DEFAULT 0")
            conn.commit()

    def close(self):
        """关闭当前线程的连接（单线程测试收尾用）。"""
        conn = getattr(self._local, "conn", None)
        if conn is not None:
            conn.close()
            self._local.conn = None

    @contextmanager
    def tx(self):
        conn = self._conn()
        try:
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise

    # -------------------------------------------------- generic helpers
    def query(self, sql: str, params: Iterable = ()) -> List[Dict[str, Any]]:
        cur = self._conn().execute(sql, tuple(params))
        return [dict(r) for r in cur.fetchall()]

    def query_one(self, sql: str, params: Iterable = ()) -> Optional[Dict[str, Any]]:
        rows = self.query(sql, params)
        return rows[0] if rows else None

    def execute(self, sql: str, params: Iterable = ()) -> int:
        with self.tx() as conn:
            cur = conn.execute(sql, tuple(params))
            return cur.rowcount

    # -------------------------------------------------- intra-second write seq
    def next_seq(self, case_id: Optional[str], created_at: str) -> int:
        """R45/G14/S15/S29：取同案同秒内写入序（跨秒归零递增）。

        - 扫描 _SEQ_TABLES 中该案 created_at 同秒行的 MAX(seq)，+1 返回；
        - 无同秒行 → 返回 1（本秒首笔写入）；
        - 线程锁串行取号，保证同进程同秒内先后写入序严格递增；
        - case_id 为 None（全局审计）时按空串域取号（跨案件全局链尾部
          顺序，不影响按案件独立的哈希链语义）。
        调用方在同一事务内与行写入一起提交，保持原子性。

        R47/G14：取号域纳入 case_snapshots.snap_seq——快照行本身是同秒
        写入序的合法占用者（MAX 候选），快照后同秒任何取号严格大于
        snap_seq，不再依赖"快照前对象行恰好已写 seq"的隐式成立。
        """
        if created_at is None:
            return 0
        cid = case_id or ""
        with self._seq_lock:
            best = 0
            for table in _SEQ_TABLES:
                row = self._conn().execute(
                    f"SELECT MAX(seq) AS m FROM {table}"
                    " WHERE case_id IS ? AND created_at=?",
                    (cid, created_at)).fetchone()
                m = row["m"] if row and row["m"] is not None else 0
                if m > best:
                    best = m
            snap_row = self._conn().execute(
                "SELECT MAX(snap_seq) AS m FROM case_snapshots"
                " WHERE case_id IS ? AND created_at=?",
                (cid, created_at)).fetchone()
            sm = snap_row["m"] if snap_row and snap_row["m"] is not None else 0
            if sm > best:
                best = sm
            return best + 1

    # -------------------------------------------------- audit hash chain
    def audit(self, case_id: Optional[str], event_type: str, *,
              run_id: Optional[str] = None, task_id: Optional[str] = None,
              version_id: Optional[int] = None, payload: Optional[Dict[str, Any]] = None) -> str:
        """追加审计事件并维护哈希链（每案件独立链）。返回 event_id。

        R45：seq 列记录同秒写入序，仅用于版本基准报告的同秒投影边界；
        不进入哈希签名体（ts 仍为秒精度，verify_audit_chain 口径不变）。
        """
        event_id = new_id("evt")
        with self.tx() as conn:
            prev = conn.execute(
                "SELECT hash FROM audit_events WHERE case_id IS ? ORDER BY rowid DESC LIMIT 1",
                (case_id,),
            ).fetchone()
            prev_hash = prev["hash"] if prev else ""
            ts = now_iso()
            seq = self.next_seq(case_id, ts)
            body = json.dumps({
                "caseId": case_id, "eventType": event_type, "runId": run_id,
                "taskId": task_id, "versionId": version_id,
                "payload": payload or {}, "ts": ts,
            }, ensure_ascii=False, sort_keys=True)
            digest = hashlib.sha256((prev_hash + body).encode("utf-8")).hexdigest()
            conn.execute(
                "INSERT INTO audit_events(event_id, case_id, event_type, run_id, task_id, version_id,"
                " payload, prev_hash, hash, created_at, seq)"
                " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                (event_id, case_id, event_type, run_id, task_id, version_id,
                 json.dumps(payload or {}, ensure_ascii=False), prev_hash, digest, ts, seq),
            )
        return event_id

    def verify_audit_chain(self, case_id: Optional[str] = None) -> Dict[str, Any]:
        if case_id is None:
            # 链按案件独立维护，全局验证需逐案件进行
            case_rows = self.query(
                "SELECT DISTINCT case_id FROM audit_events ORDER BY case_id")
            cases = [r["case_id"] for r in case_rows]
            total, broken = 0, None
            for cid in cases:
                if cid is None:
                    continue
                res = self.verify_audit_chain(cid)
                total += res["total"]
                if not res["valid"] and broken is None:
                    broken = res["brokenAt"]
            return {"total": total, "valid": broken is None, "brokenAt": broken,
                    "checkedAt": now_iso()}
        where, params = "WHERE case_id = ?", (case_id,)
        rows = self.query(
            f"SELECT * FROM audit_events {where} ORDER BY rowid", params
        )
        prev = ""
        broken_at = None
        for r in rows:
            body = json.dumps({
                "caseId": r["case_id"], "eventType": r["event_type"], "runId": r["run_id"],
                "taskId": r["task_id"], "versionId": r["version_id"],
                "payload": json.loads(r["payload"]),
                "ts": r["created_at"],
            }, ensure_ascii=False, sort_keys=True)
            expect = hashlib.sha256((prev + body).encode("utf-8")).hexdigest()
            if expect != r["hash"]:
                broken_at = r["event_id"]
                break
            prev = r["hash"]
        return {
            "total": len(rows),
            "valid": broken_at is None,
            "brokenAt": broken_at,
            "checkedAt": now_iso(),
        }

    # -------------------------------------------------- meta
    def get_meta(self, key: str, default: str = "") -> str:
        row = self.query_one("SELECT value FROM meta WHERE key=?", (key,))
        return row["value"] if row else default

    def set_meta(self, key: str, value: str):
        with self.tx() as conn:
            conn.execute(
                "INSERT INTO meta(key, value) VALUES(?,?)"
                " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (key, value),
            )

    # -------------------------------------------------- cases
    def list_cases(self) -> List[Dict[str, Any]]:
        return self.query(
            "SELECT * FROM cases ORDER BY case_id"
        )

    def get_case(self, case_id: str) -> Optional[Dict[str, Any]]:
        return self.query_one("SELECT * FROM cases WHERE case_id=?", (case_id,))

    def update_case(self, case_id: str, **fields):
        if not fields:
            return
        fields["updated_at"] = now_iso()
        cols = ", ".join(f"{k}=?" for k in fields)
        with self.tx() as conn:
            conn.execute(f"UPDATE cases SET {cols} WHERE case_id=?",
                         (*fields.values(), case_id))

    # -------------------------------------------------- versions
    def land_version(self, case_id: str, reason: str, risk_level: str,
                     state_json: Dict[str, Any], factors: List[Dict[str, Any]]) -> int:
        """提交新风险版本（事务内：快照+因子+案件指针+审计由调用方补充）。

        R45/G14/S15/S29：快照行固化 snap_seq（落版时点同秒写入序），
        与 created_at 同事务原子写入。版本基准报告的 cutoff 元组比较
        (created_at, seq) <= (cutoff, snap_seq)：同秒落版后新增对象
        （seq > snap_seq）不混入，落版前已存在对象（seq <= snap_seq）
        照常纳入。
        """
        with self.tx() as conn:
            row = conn.execute(
                "SELECT current_version FROM cases WHERE case_id=?", (case_id,)
            ).fetchone()
            version = int(row["current_version"]) + 1
            snapshot_id = new_id("snap")
            ts = now_iso()
            snap_seq = self.next_seq(case_id, ts)
            conn.execute(
                "INSERT INTO case_snapshots(snapshot_id, case_id, version, reason, risk_level,"
                " state_json, created_at, snap_seq)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (snapshot_id, case_id, version, reason, risk_level,
                 json.dumps(state_json, ensure_ascii=False), ts, snap_seq),
            )
            for f in factors:
                conn.execute(
                    "INSERT OR REPLACE INTO risk_factors(factor_key, case_id, version,"
                    " name, level, score, confidence, rationale, evidence_ids, source_tool)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?)",
                    (f["factorKey"], case_id, version, f.get("name", f["factorKey"]),
                     f.get("level", "medium"), f.get("score"), f.get("confidence", "medium"),
                     f.get("rationale", ""), json.dumps(f.get("evidenceIds", []), ensure_ascii=False),
                     f.get("sourceTool")),
                )
            conn.execute(
                "UPDATE cases SET current_version=?, current_risk_level=?, updated_at=? WHERE case_id=?",
                (version, risk_level, now_iso(), case_id),
            )
        return version

    def get_version(self, case_id: str, version: int) -> Optional[Dict[str, Any]]:
        row = self.query_one(
            "SELECT * FROM case_snapshots WHERE case_id=? AND version=?",
            (case_id, version),
        )
        if row:
            row["state"] = json.loads(row["state_json"])
            row.pop("state_json")
        return row

    def list_versions(self, case_id: str) -> List[Dict[str, Any]]:
        return self.query(
            "SELECT snapshot_id, case_id, version, reason, risk_level, created_at"
            " FROM case_snapshots WHERE case_id=? ORDER BY version",
            (case_id,),
        )

    def factor_delta(self, case_id: str, prev_version: int, curr_version: int) -> Dict[str, Any]:
        prev = {}
        for r in self.query(
                "SELECT * FROM risk_factors WHERE case_id=? AND version=?",
                (case_id, prev_version)):
            prev[r["factor_key"]] = r
        curr = {}
        for r in self.query(
                "SELECT * FROM risk_factors WHERE case_id=? AND version=?",
                (case_id, curr_version)):
            curr[r["factor_key"]] = r
        added, changed, removed = [], [], []
        for k, c in curr.items():
            p = prev.get(k)
            if p is None:
                added.append(self.factor_out(c))
            elif (p["level"], p["score"]) != (c["level"], c["score"]):
                changed.append({
                    "factorKey": k, "name": c["name"],
                    "previous": {"level": p["level"], "score": p["score"], "rationale": p["rationale"]},
                    "current": {"level": c["level"], "score": c["score"], "rationale": c["rationale"]},
                    "reason": c["rationale"],
                })
        for k, p in prev.items():
            if k not in curr:
                removed.append(self.factor_out(p))
        return {"added": added, "changed": changed, "removed": removed}

    @staticmethod
    def factor_out(r: Dict[str, Any]) -> Dict[str, Any]:
        return {
            "factorKey": r["factor_key"], "name": r["name"], "level": r["level"],
            "score": r["score"], "confidence": r["confidence"],
            "rationale": r["rationale"],
            "evidenceIds": json.loads(r["evidence_ids"] or "[]"),
            "sourceTool": r["source_tool"],
        }

    def current_factors(self, case_id: str) -> List[Dict[str, Any]]:
        case = self.get_case(case_id)
        if not case or case["current_version"] < 1:
            return []
        rows = self.query(
            "SELECT * FROM risk_factors WHERE case_id=? AND version=?",
            (case_id, case["current_version"]),
        )
        return [self.factor_out(r) for r in rows]

    # -------------------------------------------------- evidence etc (thin helpers)
    def insert(self, table: str, data: Dict[str, Any]):
        cols = ", ".join(data.keys())
        marks = ", ".join("?" for _ in data)
        with self.tx() as conn:
            conn.execute(
                f"INSERT INTO {table}({cols}) VALUES({marks})", tuple(data.values())
            )

    def update_row(self, table: str, key_field: str, key_value: str, **fields):
        if not fields:
            return
        cols = ", ".join(f"{k}=?" for k in fields)
        with self.tx() as conn:
            conn.execute(
                f"UPDATE {table} SET {cols} WHERE {key_field}=?", (*fields.values(), key_value)
            )
