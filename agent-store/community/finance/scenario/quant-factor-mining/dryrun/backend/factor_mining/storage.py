"""
因子挖掘持久化：默认 JSON 文件（DATA_DIR）；FACTOR_STORAGE_MODE=mysql 时使用 MySQL。
"""

from __future__ import annotations

import json
import os
import re
import uuid
from datetime import datetime, timezone
from pathlib import Path

try:
    from config import DATA_DIR, FACTOR_STORAGE_MODE
except ImportError:
    _root = Path(__file__).resolve().parents[2]
    DATA_DIR = str(_root / "backend" / "data")
    FACTOR_STORAGE_MODE = (os.getenv("FACTOR_STORAGE_MODE") or "json").strip().lower()

try:
    from common.logger_util import warning as _log_warn
except ImportError:
    from backend.common.logger_util import warning as _log_warn


def _require_demo_db_write():
    """仅允许本地 dryrun/演示库写操作。"""
    if (os.getenv("FACTOR_ALLOW_DEMO_DB_WRITE") or os.getenv("BOND_ALLOW_DEMO_DB_WRITE") or "").strip() not in (
        "1",
        "true",
        "TRUE",
        "yes",
    ):
        # json 模式不写 MySQL；mysql 模式须显式授权
        if (FACTOR_STORAGE_MODE or "").lower() == "mysql":
            raise RuntimeError("拒绝写库：请设置 FACTOR_ALLOW_DEMO_DB_WRITE=1，并确认仅连接本地演示库。")


def _safe_close(conn):
    try:
        conn.close()
    except Exception as exc:
        _log_warn("[FactorMiningStorage] conn.close failed: %s" % exc)


MAX_TASKS = 100
MAX_USER_PROMPT_EXAMPLES = 200
MAX_PROMPT_REQUIREMENT_LEN = 4000
MAX_PROMPT_TITLE_LEN = 120
MAX_PROMPT_POOL_ID_LEN = 64
_INDEX_CODE_RE = re.compile(r"^\d{6}\.(SH|SZ)$", re.IGNORECASE)
MAX_CUSTOM_POOLS = 40
MAX_POOL_NAME_LEN = 64
MAX_POOL_DESC_LEN = 500

_DEFAULT_POOLS = [
    {
        "id": "hs300",
        "name": "沪深300",
        "index_code": "DEMO000.SH",
        "desc": "沪深300指数成分股",
        "source": "builtin",
        "enabled": True,
        "deletable": False,
    },
    {
        "id": "zz500",
        "name": "中证500",
        "index_code": "DEMO001.SH",
        "desc": "中证500指数成分股",
        "source": "builtin",
        "enabled": True,
        "deletable": False,
    },
    {
        "id": "cyb",
        "name": "创业板指",
        "index_code": "DEMO002.SZ",
        "desc": "创业板指成分股",
        "source": "builtin",
        "enabled": True,
        "deletable": False,
    },
]

_DEFAULT_EXAMPLES = [
    {
        "id": "builtin_momentum_hs300",
        "source": "builtin",
        "category_id": "basic",
        "category_label": "基础量价",
        "pool_id": "hs300",
        "title": "短期价格动量",
        "requirement": "挖掘沪深300成分股中，基于收盘价短期动量的因子（5日收益率）",
        "created_at": "2024-01-01 00:00:00",
        "deletable": False,
    },
    {
        "id": "builtin_volatility_zz500",
        "source": "builtin",
        "category_id": "style",
        "category_label": "风格因子",
        "pool_id": "zz500",
        "title": "低波动偏好",
        "requirement": "在中证500中构建基于20日收盘价波动率（标准差）的低波动因子",
        "created_at": "2024-01-01 00:00:00",
        "deletable": False,
    },
    {
        "id": "builtin_reversal_cyb",
        "source": "builtin",
        "category_id": "basic",
        "category_label": "基础量价",
        "pool_id": "cyb",
        "title": "短期反转",
        "requirement": "在创业板指成分股中，用过去3日累计涨跌幅的负值刻画短期反转因子",
        "created_at": "2024-01-01 00:00:00",
        "deletable": False,
    },
]


def _mode():
    return (FACTOR_STORAGE_MODE or "json").strip().lower()


def _pool_deletable(p):
    if not isinstance(p, dict):
        return True
    return bool(p.get("deletable", True))


def _example_deletable(e):
    if not isinstance(e, dict):
        return True
    return bool(e.get("deletable", True))


def _normalize_index_code(s):
    t = (s or "").strip().upper()
    if not t or "." not in t:
        return ""
    a, b = t.split(".", 1)
    b = b[:2]
    if b not in ("SH", "SZ"):
        return ""
    return "%s.%s" % (a, b)


def _category_sort_key(e):
    cat = (e.get("category_id") or "").strip()
    order = {"basic": 0, "industry": 1, "style": 2}.get(cat, 9)
    return (order, (e.get("id") or ""))


def _json_dumps(obj):
    return json.dumps(obj, ensure_ascii=False, default=str)


def _summary_from_data(data):
    if not isinstance(data, dict):
        return {}
    m = data.get("metrics") or {}
    u = data.get("universe") or ""
    return {
        "pool_id": (data.get("pool_id") or "").strip() or None,
        "universe": (u[:512] if u else None),
        "start_date": data.get("start_date"),
        "end_date": data.get("end_date"),
        "primary_backtest_mode": data.get("backtest_mode"),
        "metric_total_return": m.get("total_return"),
        "metric_sharpe": m.get("sharpe"),
        "metric_max_drawdown": m.get("max_drawdown"),
    }


# ---------------------------------------------------------------------------
# JSON storage helpers
# ---------------------------------------------------------------------------


def _data_path():
    p = Path(DATA_DIR)
    p.mkdir(parents=True, exist_ok=True)
    (p / "tasks").mkdir(parents=True, exist_ok=True)
    return p


def _read_json(path, default):
    if not path.is_file():
        return default
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except Exception as e:
        _log_warn("[FactorMiningStorage-JSON] 读取失败 %s: %s" % (path, e))
        return default


def _write_json(path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=2, default=str)
    tmp.replace(path)


def _bootstrap_json_if_needed():
    base = _data_path()
    pools_path = base / "pools.json"
    examples_path = base / "prompt_examples.json"
    index_path = base / "tasks_index.json"
    if not pools_path.is_file():
        _write_json(pools_path, {"pools": list(_DEFAULT_POOLS)})
    if not examples_path.is_file():
        _write_json(examples_path, {"examples": list(_DEFAULT_EXAMPLES)})
    if not index_path.is_file():
        _write_json(index_path, {"tasks": []})


def _json_row_to_pool(p):
    return {
        "id": p.get("id"),
        "name": p.get("name") or p.get("id"),
        "index_code": p.get("index_code") or "",
        "desc": p.get("desc") or p.get("description") or "",
        "source": p.get("source") or "custom",
        "enabled": bool(p.get("enabled", True)),
        "deletable": _pool_deletable(p),
    }


def _json_append_task(task_record):
    _bootstrap_json_if_needed()
    base = _data_path()
    tid = task_record.get("id")
    if not tid:
        return False
    task_path = base / "tasks" / ("%s.json" % tid)
    _write_json(task_path, task_record)
    index_path = base / "tasks_index.json"
    idx = _read_json(index_path, {"tasks": []})
    tasks = idx.get("tasks") or []
    data = task_record.get("data")
    summ = _summary_from_data(data) if data else {}
    entry = {
        "id": tid,
        "created_at": task_record.get("created_at") or datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "prompt": task_record.get("prompt") or "",
        "status": task_record.get("status") or "ok",
        "message": task_record.get("message"),
        "pool_id": summ.get("pool_id"),
        "universe": (summ.get("universe") or "")[:200],
        "summary": {
            "total_return": summ.get("metric_total_return"),
            "sharpe": summ.get("metric_sharpe"),
            "max_drawdown": summ.get("metric_max_drawdown"),
        },
    }
    tasks = [t for t in tasks if t.get("id") != tid]
    tasks.insert(0, entry)
    tasks = tasks[:MAX_TASKS]
    keep_ids = {t.get("id") for t in tasks}
    for fp in (base / "tasks").glob("*.json"):
        if fp.stem not in keep_ids:
            try:
                fp.unlink()
            except Exception as exc:
                _log_warn("[FactorMiningStorage-JSON] unlink failed %s: %s" % (fp, exc))
    _write_json(index_path, {"tasks": tasks})
    return True


def _json_list_tasks(limit=50):
    _bootstrap_json_if_needed()
    idx = _read_json(_data_path() / "tasks_index.json", {"tasks": []})
    tasks = idx.get("tasks") or []
    lim = max(1, min(int(limit or 50), 100))
    out = []
    for t in tasks[:lim]:
        out.append(
            {
                "id": t.get("id"),
                "created_at": t.get("created_at") or "",
                "prompt": (t.get("prompt") or "")[:500],
                "status": t.get("status") or "ok",
                "message": t.get("message"),
                "pool_id": t.get("pool_id"),
                "universe": (t.get("universe") or "")[:200],
                "summary": t.get("summary") or {},
            }
        )
    return out


def _json_get_task(task_id):
    if not task_id:
        return None
    _bootstrap_json_if_needed()
    path = _data_path() / "tasks" / ("%s.json" % task_id)
    if not path.is_file():
        return None
    rec = _read_json(path, None)
    return rec if isinstance(rec, dict) else None


def _json_delete_task(task_id):
    if not task_id:
        return False
    _bootstrap_json_if_needed()
    base = _data_path()
    path = base / "tasks" / ("%s.json" % task_id)
    if not path.is_file():
        return False
    try:
        path.unlink()
    except Exception:
        return False
    idx = _read_json(base / "tasks_index.json", {"tasks": []})
    tasks = [t for t in (idx.get("tasks") or []) if t.get("id") != task_id]
    _write_json(base / "tasks_index.json", {"tasks": tasks})
    return True


def _json_list_pools_public(for_select=False):
    _bootstrap_json_if_needed()
    doc = _read_json(_data_path() / "pools.json", {"pools": []})
    out = []
    for row in doc.get("pools") or []:
        p = _json_row_to_pool(row)
        if for_select and not p.get("enabled", True):
            continue
        out.append(
            {
                "id": p["id"],
                "name": p["name"],
                "index_code": p["index_code"],
                "desc": p["desc"],
                "source": p["source"],
                "enabled": p["enabled"],
                "deletable": p["deletable"],
            }
        )
    return out


def _json_get_pool(pool_id):
    pid = (pool_id or "").strip()
    if not pid:
        return None
    for p in _json_list_pools_public(for_select=False):
        if p.get("id") == pid:
            return p
    return None


def _json_add_custom_pool(name, index_code, desc=None):
    name = (name or "").strip()
    index_code = _normalize_index_code(index_code)
    desc = (desc or "").strip() or None
    if not name:
        return None, "请输入标的池名称"
    if not index_code or not _INDEX_CODE_RE.match(index_code):
        return None, "指数代码须为 Tushare 格式，如 DEMO000.SH 或 DEMO002.SZ"
    if len(name) > MAX_POOL_NAME_LEN:
        return None, "名称过长"
    if desc and len(desc) > MAX_POOL_DESC_LEN:
        return None, "说明过长"
    _bootstrap_json_if_needed()
    path = _data_path() / "pools.json"
    doc = _read_json(path, {"pools": []})
    pools = doc.get("pools") or []
    n_custom = sum(1 for p in pools if _pool_deletable(p))
    if n_custom >= MAX_CUSTOM_POOLS:
        return None, "自定义标的池数量已达上限（%d 个）" % MAX_CUSTOM_POOLS
    if any((p.get("name") or "").strip() == name for p in pools):
        return None, "已存在同名称的标的池"
    pool_id = "CUSTOM_" + uuid.uuid4().hex[:12].upper()
    rec = {
        "id": pool_id,
        "name": name,
        "index_code": index_code,
        "desc": desc or "自定义指数标的池",
        "source": "custom",
        "enabled": True,
        "deletable": True,
    }
    pools.append(rec)
    _write_json(path, {"pools": pools})
    return rec, None


def _json_delete_pool(pool_id):
    pid = (pool_id or "").strip()
    if not pid:
        return False, "not_found"
    _bootstrap_json_if_needed()
    path = _data_path() / "pools.json"
    doc = _read_json(path, {"pools": []})
    pools = doc.get("pools") or []
    target = next((p for p in pools if p.get("id") == pid), None)
    if not target:
        return False, "not_found"
    if not _pool_deletable(target):
        return False, "protected"
    pools = [p for p in pools if p.get("id") != pid]
    _write_json(path, {"pools": pools})
    return True, None


def _json_set_pool_enabled(pool_id, enabled):
    pid = (pool_id or "").strip()
    if not pid:
        return False
    _bootstrap_json_if_needed()
    path = _data_path() / "pools.json"
    doc = _read_json(path, {"pools": []})
    pools = doc.get("pools") or []
    ok = False
    for p in pools:
        if p.get("id") == pid:
            p["enabled"] = bool(enabled)
            ok = True
            break
    if not ok:
        return False
    _write_json(path, {"pools": pools})
    return True


def _json_list_prompt_examples():
    _bootstrap_json_if_needed()
    doc = _read_json(_data_path() / "prompt_examples.json", {"examples": []})
    preset, custom = [], []
    for row in doc.get("examples") or []:
        del_ok = _example_deletable(row)
        row_out = {
            "id": row.get("id"),
            "source": (row.get("source") or "user").strip(),
            "pool_id": row.get("pool_id"),
            "title": row.get("title"),
            "requirement": row.get("requirement"),
            "created_at": row.get("created_at") or row.get("example_created_at"),
            "category_id": row.get("category_id"),
            "category_label": row.get("category_label"),
            "deletable": del_ok,
        }
        (preset if not del_ok else custom).append(row_out)
    preset.sort(key=_category_sort_key)
    custom.sort(key=lambda u: u.get("created_at") or "", reverse=True)
    return preset + custom


def _json_add_prompt_example(pool_id, requirement, title=None):
    pool_id = (pool_id or "").strip()
    requirement = (requirement or "").strip()
    t = (title or "").strip() or None
    if not pool_id or not requirement:
        return None, "pool_id 与 requirement 不能为空"
    if not _json_get_pool(pool_id):
        return None, "标的池不存在，请先在「标的池」页从服务端加载配置"
    if len(pool_id) > MAX_PROMPT_POOL_ID_LEN:
        return None, "pool_id 过长"
    if len(requirement) > MAX_PROMPT_REQUIREMENT_LEN:
        return None, "requirement 过长（最多 %d 字）" % MAX_PROMPT_REQUIREMENT_LEN
    if t and len(t) > MAX_PROMPT_TITLE_LEN:
        return None, "title 过长"
    _bootstrap_json_if_needed()
    path = _data_path() / "prompt_examples.json"
    doc = _read_json(path, {"examples": []})
    examples = doc.get("examples") or []
    n_user = sum(1 for e in examples if _example_deletable(e))
    if n_user >= MAX_USER_PROMPT_EXAMPLES:
        return None, "自定义样例数量已达上限（%d 条）" % MAX_USER_PROMPT_EXAMPLES
    eid = "ex_" + str(uuid.uuid4())
    ca = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
    rec = {
        "id": eid,
        "source": "user",
        "pool_id": pool_id,
        "requirement": requirement,
        "title": t,
        "created_at": ca,
        "deletable": True,
    }
    examples.append(rec)
    _write_json(path, {"examples": examples})
    return rec, None


def _json_delete_prompt_example(example_id):
    eid = (example_id or "").strip()
    if not eid:
        return False
    _bootstrap_json_if_needed()
    path = _data_path() / "prompt_examples.json"
    doc = _read_json(path, {"examples": []})
    examples = doc.get("examples") or []
    target = next((e for e in examples if e.get("id") == eid), None)
    if not target:
        return False
    if not _example_deletable(target):
        return False
    examples = [e for e in examples if e.get("id") != eid]
    _write_json(path, {"examples": examples})
    return True


# ---------------------------------------------------------------------------
# MySQL storage (simplified from original)
# ---------------------------------------------------------------------------


def _get_conn():
    try:
        from api.database_api import get_connection
    except ImportError:
        from backend.api.database_api import get_connection
    return get_connection()


def _mysql_append_task(task_record):

    _require_demo_db_write()
    conn = _get_conn()
    if not conn:
        return False
    conn.autocommit(False)
    tid = task_record.get("id")
    if not tid:
        return False
    data = task_record.get("data")
    summ = _summary_from_data(data) if data else {}
    created_at = task_record.get("created_at")
    if not created_at:
        created_at = datetime.now(timezone.utc).isoformat(timespec="seconds")
    ca = str(created_at).replace("T", " ")[:19]
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute(
                """
                INSERT INTO factor_mining_tasks (
                    task_id, created_at, prompt, status, message,
                    pool_id, universe, start_date, end_date, primary_backtest_mode,
                    metric_total_return, metric_sharpe, metric_max_drawdown
                ) VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
                """,
                (
                    tid,
                    ca,
                    task_record.get("prompt") or "",
                    task_record.get("status") or "ok",
                    task_record.get("message"),
                    summ.get("pool_id"),
                    summ.get("universe"),
                    summ.get("start_date"),
                    summ.get("end_date"),
                    summ.get("primary_backtest_mode"),
                    summ.get("metric_total_return"),
                    summ.get("metric_sharpe"),
                    summ.get("metric_max_drawdown"),
                ),
            )
            if data is not None:
                _require_demo_db_write()
                cur.execute(
                    "INSERT INTO factor_mining_task_payload (task_id, payload_json) VALUES (%s, %s)",
                    (tid, _json_dumps(data)),
                )
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute(
                """
                DELETE FROM factor_mining_tasks WHERE task_id NOT IN (
                    SELECT tid FROM (
                        SELECT task_id AS tid FROM factor_mining_tasks
                        ORDER BY created_at DESC LIMIT %s
                    ) x
                )
                """,
                (MAX_TASKS,),
            )
        conn.commit()
        return True
    except Exception as e:
        try:
            conn.rollback()
        except Exception as exc:
            _log_warn("[FactorMiningStorage] ignored: %s" % exc)
        _log_warn("[FactorMiningStorage-DB] append_task 失败: %s" % e)
        return False
    finally:
        _safe_close(conn)


def _mysql_list_tasks(limit=50):
    conn = _get_conn()
    if not conn:
        return []
    try:
        with conn.cursor() as cur:
            cur.execute(
                """
                SELECT task_id, created_at, prompt, status, message, pool_id, universe,
                       metric_total_return, metric_sharpe, metric_max_drawdown
                FROM factor_mining_tasks ORDER BY created_at DESC LIMIT %s
                """,
                (limit,),
            )
            rows = cur.fetchall() or []
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] list_tasks 失败: %s" % e)
        return []
    finally:
        _safe_close(conn)
    out = []
    for t in rows:
        ca = t.get("created_at")
        if hasattr(ca, "isoformat"):
            ca = ca.isoformat(timespec="seconds")
        out.append(
            {
                "id": t.get("task_id"),
                "created_at": ca or "",
                "prompt": (t.get("prompt") or "")[:500],
                "status": t.get("status") or "ok",
                "message": t.get("message"),
                "pool_id": t.get("pool_id"),
                "universe": (t.get("universe") or "")[:200],
                "summary": {
                    "total_return": t.get("metric_total_return"),
                    "sharpe": t.get("metric_sharpe"),
                    "max_drawdown": t.get("metric_max_drawdown"),
                },
            }
        )
    return out


def _mysql_get_task(task_id):
    if not task_id:
        return None
    conn = _get_conn()
    if not conn:
        return None
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT * FROM factor_mining_tasks WHERE task_id = %s", (task_id,))
            row = cur.fetchone()
            if not row:
                return None
            cur.execute(
                "SELECT payload_json FROM factor_mining_task_payload WHERE task_id = %s",
                (task_id,),
            )
            prow = cur.fetchone()
        data = None
        if prow and prow.get("payload_json"):
            try:
                data = json.loads(prow["payload_json"])
            except Exception as exc:
                _log_warn("[FactorMiningStorage-DB] payload json 解析失败: %s" % exc)
                data = None
        ca = row.get("created_at")
        if hasattr(ca, "isoformat"):
            ca = ca.isoformat(timespec="seconds")
        return {
            "id": row["task_id"],
            "created_at": ca or "",
            "prompt": row.get("prompt"),
            "status": row.get("status") or "ok",
            "message": row.get("message"),
            "data": data,
        }
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] get_task 失败: %s" % e)
        return None
    finally:
        _safe_close(conn)


def _mysql_delete_task(task_id):
    if not task_id:
        return False
    conn = _get_conn()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute("DELETE FROM factor_mining_tasks WHERE task_id = %s", (task_id,))
            ok = cur.rowcount > 0
        conn.commit()
        return ok
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] delete_task 失败: %s" % e)
        return False
    finally:
        _safe_close(conn)


def _mysql_row_to_pool_dict(row):
    return {
        "id": row["id"],
        "name": row.get("name") or row["id"],
        "index_code": row.get("index_code") or "",
        "desc": row.get("description") or "",
        "source": row.get("source") or "custom",
        "enabled": bool(row.get("enabled", 1)),
        "deletable": _pool_deletable({"deletable": row.get("deletable", 1)}),
    }


def _mysql_list_pools_public(for_select=False):
    conn = _get_conn()
    if not conn:
        return []
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT * FROM factor_mining_pools ORDER BY id ASC")
            rows = cur.fetchall() or []
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] list_pools 失败: %s" % e)
        return []
    finally:
        _safe_close(conn)
    out = []
    for row in rows:
        p = _mysql_row_to_pool_dict(row)
        if for_select and not p.get("enabled", True):
            continue
        out.append(
            {
                "id": p["id"],
                "name": p["name"],
                "index_code": p["index_code"],
                "desc": p["desc"],
                "source": p["source"],
                "enabled": p["enabled"],
                "deletable": p["deletable"],
            }
        )
    return out


def _mysql_get_pool(pool_id):
    pid = (pool_id or "").strip()
    if not pid:
        return None
    conn = _get_conn()
    if not conn:
        return None
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT * FROM factor_mining_pools WHERE id = %s", (pid,))
            row = cur.fetchone()
        return _mysql_row_to_pool_dict(row) if row else None
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] get_pool 失败: %s" % e)
        return None
    finally:
        _safe_close(conn)


def _mysql_add_custom_pool(name, index_code, desc=None):
    name = (name or "").strip()
    index_code = _normalize_index_code(index_code)
    desc = (desc or "").strip() or None
    if not name:
        return None, "请输入标的池名称"
    if not index_code or not _INDEX_CODE_RE.match(index_code):
        return None, "指数代码须为 Tushare 格式，如 DEMO000.SH 或 DEMO002.SZ"
    pool_id = "CUSTOM_" + uuid.uuid4().hex[:12].upper()
    conn = _get_conn()
    if not conn:
        return None, "数据库连接失败"
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT COUNT(*) AS n FROM factor_mining_pools WHERE deletable = 1")
            row = cur.fetchone()
            n_custom = (row or {}).get("n") or 0
            if n_custom >= MAX_CUSTOM_POOLS:
                return None, "自定义标的池数量已达上限（%d 个）" % MAX_CUSTOM_POOLS
            _require_demo_db_write()
            cur.execute("SELECT 1 FROM factor_mining_pools WHERE name = %s LIMIT 1", (name,))
            if cur.fetchone():
                return None, "已存在同名称的标的池"
            cur.execute(
                """
                INSERT INTO factor_mining_pools (id, name, index_code, description, source, enabled, deletable)
                VALUES (%s, %s, %s, %s, 'custom', 1, 1)
                """,
                (pool_id, name, index_code, desc or "自定义指数标的池"),
            )
        conn.commit()
    except Exception as e:
        return None, "写入失败：%s" % e
    finally:
        _safe_close(conn)
    return {
        "id": pool_id,
        "name": name,
        "index_code": index_code,
        "desc": desc or "自定义指数标的池",
        "source": "custom",
        "enabled": True,
        "deletable": True,
    }, None


def _mysql_delete_pool(pool_id):
    pid = (pool_id or "").strip()
    if not pid:
        return False, "not_found"
    conn = _get_conn()
    if not conn:
        return False, "not_found"
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT * FROM factor_mining_pools WHERE id = %s", (pid,))
            row = cur.fetchone()
            if not row:
                return False, "not_found"
            if not _pool_deletable(_mysql_row_to_pool_dict(row)):
                return False, "protected"
            _require_demo_db_write()
            cur.execute("DELETE FROM factor_mining_pools WHERE id = %s", (pid,))
        conn.commit()
        return True, None
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] delete_pool 失败: %s" % e)
        return False, "not_found"
    finally:
        _safe_close(conn)


def _mysql_set_pool_enabled(pool_id, enabled):
    pid = (pool_id or "").strip()
    if not pid:
        return False
    conn = _get_conn()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute("UPDATE factor_mining_pools SET enabled = %s WHERE id = %s", (1 if enabled else 0, pid))
            ok = cur.rowcount > 0
        conn.commit()
        return ok
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] set_pool_enabled 失败: %s" % e)
        return False
    finally:
        _safe_close(conn)


def _mysql_list_prompt_examples():
    conn = _get_conn()
    if not conn:
        return []
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT * FROM factor_mining_prompt_examples")
            rows = cur.fetchall() or []
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] list_prompt_examples 失败: %s" % e)
        return []
    finally:
        _safe_close(conn)
    preset, custom = [], []
    for row in rows:
        del_ok = _example_deletable({"deletable": row.get("deletable", 1)})
        row_out = {
            "id": row["id"],
            "source": (row.get("source") or "user").strip(),
            "pool_id": row.get("pool_id"),
            "title": row.get("title"),
            "requirement": row.get("requirement"),
            "created_at": row.get("example_created_at"),
            "category_id": row.get("category_id"),
            "category_label": row.get("category_label"),
            "deletable": del_ok,
        }
        (preset if not del_ok else custom).append(row_out)
    preset.sort(key=_category_sort_key)
    custom.sort(key=lambda u: u.get("created_at") or "", reverse=True)
    return preset + custom


def _mysql_add_prompt_example(pool_id, requirement, title=None):
    pool_id = (pool_id or "").strip()
    requirement = (requirement or "").strip()
    t = (title or "").strip() or None
    if not pool_id or not requirement:
        return None, "pool_id 与 requirement 不能为空"
    if not _mysql_get_pool(pool_id):
        return None, "标的池不存在，请先在「标的池」页从服务端加载配置"
    eid = "ex_" + str(uuid.uuid4())
    ca = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
    conn = _get_conn()
    if not conn:
        return None, "数据库连接失败"
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute(
                """
                INSERT INTO factor_mining_prompt_examples
                (id, source, category_id, category_label, pool_id, title, requirement, deletable, example_created_at)
                VALUES (%s, 'user', NULL, NULL, %s, %s, %s, 1, %s)
                """,
                (eid, pool_id, t, requirement, ca),
            )
        conn.commit()
    except Exception as e:
        return None, "写入失败：%s" % e
    finally:
        _safe_close(conn)
    return {
        "id": eid,
        "source": "user",
        "pool_id": pool_id,
        "requirement": requirement,
        "title": t,
        "created_at": ca,
        "deletable": True,
    }, None


def _mysql_delete_prompt_example(example_id):
    eid = (example_id or "").strip()
    if not eid:
        return False
    conn = _get_conn()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT * FROM factor_mining_prompt_examples WHERE id = %s", (eid,))
            row = cur.fetchone()
            if not row:
                return False
            if not _example_deletable({"deletable": row.get("deletable", 1)}):
                return False
            _require_demo_db_write()
            cur.execute("DELETE FROM factor_mining_prompt_examples WHERE id = %s", (eid,))
        conn.commit()
        return True
    except Exception as e:
        _log_warn("[FactorMiningStorage-DB] delete_prompt_example 失败: %s" % e)
        return False
    finally:
        _safe_close(conn)


# ---------------------------------------------------------------------------
# Public API
# ---------------------------------------------------------------------------


def append_task(task_record):
    if _mode() == "mysql":
        return _mysql_append_task(task_record)
    return _json_append_task(task_record)


def list_tasks(limit=50):
    if _mode() == "mysql":
        return _mysql_list_tasks(limit=limit)
    return _json_list_tasks(limit=limit)


def get_task(task_id):
    if _mode() == "mysql":
        return _mysql_get_task(task_id)
    return _json_get_task(task_id)


def delete_task(task_id):
    if _mode() == "mysql":
        return _mysql_delete_task(task_id)
    return _json_delete_task(task_id)


def new_task_id():
    return str(uuid.uuid4())


def list_pools_public(for_select=False):
    if _mode() == "mysql":
        return _mysql_list_pools_public(for_select=for_select)
    return _json_list_pools_public(for_select=for_select)


def get_pool(pool_id):
    if _mode() == "mysql":
        return _mysql_get_pool(pool_id)
    return _json_get_pool(pool_id)


def get_pool_index_code(pool_id):
    p = get_pool(pool_id)
    if not p:
        return ""
    return _normalize_index_code(p.get("index_code")) or ""


def pool_exists(pool_id):
    return get_pool(pool_id) is not None


def add_custom_pool(name, index_code, desc=None):
    if _mode() == "mysql":
        return _mysql_add_custom_pool(name, index_code, desc=desc)
    return _json_add_custom_pool(name, index_code, desc=desc)


def delete_pool(pool_id):
    if _mode() == "mysql":
        return _mysql_delete_pool(pool_id)
    return _json_delete_pool(pool_id)


def set_pool_enabled(pool_id, enabled):
    if _mode() == "mysql":
        return _mysql_set_pool_enabled(pool_id, enabled)
    return _json_set_pool_enabled(pool_id, enabled)


def list_prompt_examples():
    if _mode() == "mysql":
        return _mysql_list_prompt_examples()
    return _json_list_prompt_examples()


def add_prompt_example(pool_id, requirement, title=None):
    if _mode() == "mysql":
        return _mysql_add_prompt_example(pool_id, requirement, title=title)
    return _json_add_prompt_example(pool_id, requirement, title=title)


def delete_prompt_example(example_id):
    if _mode() == "mysql":
        return _mysql_delete_prompt_example(example_id)
    return _json_delete_prompt_example(example_id)
