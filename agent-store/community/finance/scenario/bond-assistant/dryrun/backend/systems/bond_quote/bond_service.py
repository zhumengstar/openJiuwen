"""
债券报价助手 - 业务层：债券房间与聊天记录、报价解析与采纳。
房间列表、聊天、解析、采纳、最终报价均走 MySQL。
"""

import json
import logging
import time
from datetime import date, datetime
from decimal import Decimal

import pymysql

logger = logging.getLogger(__name__)

try:
    from api import database_api
except ImportError:
    from backend.api import database_api

try:
    from systems.bond_quote.quote_parser import parse_quote_message
except ImportError:
    from backend.systems.bond_quote.quote_parser import parse_quote_message


def _require_demo_db_write():
    """仅允许本地演示库写操作；未显式授权则拒绝，防止误连生产。"""
    import os

    if (os.getenv("BOND_ALLOW_DEMO_DB_WRITE") or "").strip() not in ("1", "true", "TRUE", "yes"):
        raise RuntimeError("拒绝写库：请设置 BOND_ALLOW_DEMO_DB_WRITE=1，并确认 DB_* 仅指向本地 dryrun/演示库。")


def _bond_parse_svc_log(msg):
    try:
        from backend.systems.bond_quote.bond_llm_config import bond_parse_verbose_log

        if not bond_parse_verbose_log():
            return
        from backend.common.logger_util import info as _info

        _info(msg)
    except Exception:
        try:
            from systems.bond_quote.bond_llm_config import bond_parse_verbose_log

            if not bond_parse_verbose_log():
                return
            from common.logger_util import info as _info

            _info(msg)
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_rooms():
    """
    获取所有债券房间列表（MySQL）。
    返回: list of dict (id, room_id, issue_code, issuer_name, ...)，异常返回 []。
    """
    conn = database_api.get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute("""
                SELECT id, room_id, room_name, issue_code, issuer_name, credit_rating, issue_scale,
                       payment_date, bookrunner, issue_date, status, create_time, update_time
                FROM bond_room
                WHERE status = 1
                ORDER BY id
            """)
            rows = cur.fetchall() or []
        return [dict(r) for r in rows]
    except Exception as e:
        _bond_parse_svc_log("[bond_quote][get_rooms] DB query failed: %s" % e)
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_room_name(room_id):
    """根据 room_id 获取群名称（room_name）。优先从 get_rooms 取，否则查 DB。未找到返回 room_id。"""
    if not (room_id or "").strip():
        return room_id or ""
    rooms = get_rooms()
    for r in rooms:
        if (r.get("room_id") or "").strip() == (room_id or "").strip():
            return (r.get("room_name") or "").strip() or (room_id or "").strip()
    conn = database_api.get_connection()
    if not conn:
        return (room_id or "").strip()
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute("SELECT room_name FROM bond_room WHERE room_id = %s LIMIT 1", ((room_id or "").strip(),))
            row = cur.fetchone()
            if row and row.get("room_name"):
                return (row.get("room_name") or "").strip()
    except Exception as _exc:
        logger.debug("ignored: %s", _exc)
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
    return (room_id or "").strip()


def get_bond_info_panel(room_id):
    """
    右侧「发行信息」面板：结构化字段来自 bond_room（小广告解析入库），
    ad_chat_messages 为群内 corpus_type=2 的原文列表（与聊天展示同源）。
    """
    room_id = (room_id or "").strip()
    if not room_id:
        return {"room": {}, "ad_chat_messages": []}
    conn = database_api.get_connection()
    if not conn:
        return {"room": {}, "ad_chat_messages": []}
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT id, room_id, room_name, issue_code, issuer_name, credit_rating, issue_scale,
                       payment_date, bookrunner, issue_date, status, create_time, update_time
                FROM bond_room WHERE room_id = %s LIMIT 1
                """,
                (room_id,),
            )
            room = cur.fetchone()
            room = dict(room) if room else {}
            cur.execute(
                """
                SELECT id, speak_time, raw_content
                FROM bond_chat_log
                WHERE room_id = %s AND corpus_type = 2
                ORDER BY speak_time ASC, id ASC
                """,
                (room_id,),
            )
            ads = [dict(a) for a in (cur.fetchall() or [])]
        return {"room": room, "ad_chat_messages": ads}
    except Exception:
        return {"room": {}, "ad_chat_messages": []}
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def _enrich_wx_name(rows):
    """为聊天记录补全 wx_name。就地修改 rows，并返回 rows。"""
    if not rows:
        return rows
    wxids = list({(r.get("speaker_wxid") or "").strip() for r in rows if (r.get("speaker_wxid") or "").strip()})
    if not wxids:
        return rows
    conn = database_api.get_connection()
    if not conn:
        return rows
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            placeholders = ",".join(["%s"] * len(wxids))
            cur.execute("SELECT wxid, wx_name FROM bond_member WHERE wxid IN (" + placeholders + ")", wxids)
            mapping = {row["wxid"]: (row.get("wx_name") or "").strip() or None for row in (cur.fetchall() or [])}
        for r in rows:
            if r.get("wx_name") is None or (isinstance(r.get("wx_name"), str) and not r.get("wx_name").strip()):
                r["wx_name"] = mapping.get((r.get("speaker_wxid") or "").strip())
    except Exception as _exc:
        logger.debug("ignored: %s", _exc)
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
    return rows


def _parse_speak_time(s):
    """将 speak_time 字符串或 datetime 转为可比较。支持 'YYYY-MM-DD HH:MM:SS'、'YYYY-MM-DDTHH:MM:SS'、带毫秒等。"""
    if s is None:
        return None
    if isinstance(s, datetime):
        return s
    s = (str(s or "").strip().replace("T", " ").split(".")[0])[:19]
    if not s:
        return None
    try:
        if len(s) >= 19:
            return datetime.strptime(s[:19], "%Y-%m-%d %H:%M:%S")
        if len(s) >= 16:
            return datetime.strptime(s[:16], "%Y-%m-%d %H:%M")
        if len(s) >= 10:
            return datetime.strptime(s[:10], "%Y-%m-%d")
    except Exception as _exc:
        logger.debug("ignored: %s", _exc)
    return None


def get_chat_logs(room_id, before_time=None, after_time=None):
    """
    获取指定房间的聊天记录（MySQL）。
    可选：before_time 只返回 speak_time <= before_time；after_time 只返回 speak_time > after_time。
    同时传时返回 after_time < speak_time <= before_time。
    """
    conn = database_api.get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            sql = """
                SELECT c.id, c.room_id, c.corpus_id, c.speaker_wxid, m.wx_name, c.speak_time, c.raw_content,
                       c.corpus_type, c.process_status, c.parsed_json, c.create_time, c.update_time
                FROM bond_chat_log c
                LEFT JOIN bond_member m ON c.speaker_wxid = m.wxid
                WHERE c.room_id = %s
            """
            params = [room_id]
            if after_time:
                params.append(after_time if isinstance(after_time, datetime) else after_time)
                sql += " AND speak_time > %s"
            if before_time:
                params.append(before_time if isinstance(before_time, datetime) else before_time)
                sql += " AND speak_time <= %s"
            sql += " ORDER BY speak_time ASC, corpus_id ASC"
            cur.execute(sql, params)
            rows = cur.fetchall() or []
        return [dict(r) for r in rows]
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_unparsed_chat_logs(room_id, before_time=None, after_time=None):
    """
    获取指定房间、时间范围内且 process_status=0（未处理）的聊天记录。仅查 DB。
    用于「开始解析」时只解析未解析过的报价消息。
    """
    conn = database_api.get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            sql = """
                SELECT c.id, c.room_id, c.corpus_id, c.speaker_wxid,
                       m.wx_name, m.institution_name AS member_institution,
                       c.speak_time, c.raw_content, c.corpus_type,
                       c.process_status, c.parsed_json,
                       c.create_time, c.update_time
                FROM bond_chat_log c
                LEFT JOIN bond_member m ON c.speaker_wxid = m.wxid
                WHERE c.room_id = %s AND c.process_status = 0
            """
            params = [room_id]
            if after_time:
                params.append(after_time if isinstance(after_time, datetime) else after_time)
                sql += " AND speak_time > %s"
            if before_time:
                params.append(before_time if isinstance(before_time, datetime) else before_time)
                sql += " AND speak_time <= %s"
            sql += " ORDER BY speak_time ASC, corpus_id ASC"
            cur.execute(sql, params)
            rows = cur.fetchall() or []
        _enrich_wx_name(rows)
        for r in rows:
            if r.get("wx_name") is None and r.get("member_institution") is None:
                r["wx_name"] = r.get("member_institution") or ""
        return [dict(r) for r in rows]
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def count_unparsed_chat_logs(room_id, before_time=None, after_time=None):
    """
    与 get_unparsed_chat_logs 相同时间条件，统计待解析语料条数（按条，不按 speaker 去重）。
    """
    conn = database_api.get_connection()
    if not conn:
        return 0
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            sql = """
                SELECT COUNT(*) AS c
                FROM bond_chat_log c
                WHERE c.room_id = %s
                  AND c.process_status = 0
            """
            params = [room_id]
            if after_time:
                params.append(after_time if isinstance(after_time, datetime) else after_time)
                sql += " AND speak_time > %s"
            if before_time:
                params.append(before_time if isinstance(before_time, datetime) else before_time)
                sql += " AND speak_time <= %s"
            cur.execute(sql, params)
            row = cur.fetchone()
        return int(row.get("c") or 0) if row else 0
    except Exception:
        return 0
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_room_tranches(room_id):
    """获取某群的债券品种列表，用于解析时缺省 tranche_name。"""
    conn = database_api.get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                "SELECT tranche_name FROM bond_bond_tranche WHERE room_id = %s ORDER BY sort_order ASC, id ASC",
                (room_id,),
            )
            rows = cur.fetchall() or []
        return [r.get("tranche_name") for r in rows if r.get("tranche_name")]
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def _format_speak_time_for_bccp(val):
    if isinstance(val, datetime):
        return val.strftime("%Y-%m-%d %H:%M:%S")
    s = str(val or "").strip()
    return s[:19] if len(s) >= 19 else s


def _json_safe(obj):
    """将 MySQL datetime/Decimal 等转为可 JSON 序列化结构（供 BCCP 使用）。"""
    if obj is None or isinstance(obj, (str, int, float, bool)):
        return obj
    if isinstance(obj, datetime):
        return obj.strftime("%Y-%m-%d %H:%M:%S")
    if isinstance(obj, Decimal):
        return float(obj)
    if isinstance(obj, dict):
        return {str(k): _json_safe(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [_json_safe(x) for x in obj]
    # date / timedelta 等
    if isinstance(obj, date):
        return obj.isoformat()
    return str(obj)


def _build_bond_context_for_room(room_id):
    panel = get_bond_info_panel(room_id)
    room = dict(panel.get("room") or {})
    tranches = []
    conn = database_api.get_connection()
    if conn:
        try:
            with conn.cursor(pymysql.cursors.DictCursor) as cur:
                cur.execute(
                    """
                    SELECT tranche_name, bond_code, term, rate_range, credit_enhancement, sort_order
                    FROM bond_bond_tranche WHERE room_id=%s ORDER BY sort_order ASC, id ASC
                    """,
                    (room_id,),
                )
                tranches = [dict(r) for r in (cur.fetchall() or [])]
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        finally:
            try:
                conn.close()
            except Exception as _exc:
                logger.debug("ignored: %s", _exc)
    ctx = {
        "room_name": room.get("room_name") or "",
        "issuer": room.get("issuer_name") or "",
        "room": _json_safe(room),
        "tranches": _json_safe(tranches),
    }
    if room.get("issue_code"):
        ctx["issue_code"] = room["issue_code"]
    return ctx


def _log_to_bccp_message(log):
    mid = log.get("id")
    return {
        "message_id": str(mid) if mid is not None else "",
        "corpus_id": log.get("corpus_id"),
        "corpus_type": int(log.get("corpus_type") or 1),
        "speaker_id": (log.get("speaker_wxid") or "").strip(),
        "speaker_name": log.get("wx_name"),
        "institution_name": ((log.get("member_institution") or log.get("institution_name") or "").strip() or None),
        "speak_time": _format_speak_time_for_bccp(log.get("speak_time")),
        "raw_content": log.get("raw_content") or "",
    }


def _persist_quote_rows(cursor, conn, chat_log_id, rows):
    _require_demo_db_write()
    cursor.execute("DELETE FROM bond_chat_parse_result WHERE chat_log_id = %s", (chat_log_id,))
    if not rows:
        cursor.execute(
            "UPDATE bond_chat_log SET parsed_json = NULL, process_status = 3 WHERE id = %s",
            (chat_log_id,),
        )
        conn.commit()
        return True, []
    parsed_json = json.dumps({"bids": rows, "source": "bond_parse"}, ensure_ascii=False)
    cursor.execute(
        "UPDATE bond_chat_log SET parsed_json = %s, process_status = 2 WHERE id = %s",
        (parsed_json, chat_log_id),
    )
    stored_rows = []
    for bid_seq, row in enumerate(rows):
        cursor.execute(
            """
            INSERT INTO bond_chat_parse_result
            (chat_log_id, bid_seq, account, llm_bid_id, institution_name, tranche_name, bid_rate, bid_quantity,
             volume_raw, limit_ratio, avoid_institution, custom_remark, holding_type, status, original_text)
            VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
            """,
            (
                chat_log_id,
                bid_seq,
                row.get("account"),
                row.get("llm_bid_id"),
                row.get("institution_name"),
                row.get("tranche_name"),
                row.get("bid_rate"),
                row.get("bid_quantity"),
                row.get("volume_raw"),
                row.get("limit_ratio"),
                row.get("avoid_institution"),
                row.get("custom_remark"),
                row.get("holding_type"),
                row.get("status"),
                (row.get("original_text") or "")[:2000],
            ),
        )
        stored = dict(row)
        stored["parse_result_id"] = cursor.lastrowid
        stored_rows.append(stored)
    conn.commit()
    return True, stored_rows


def run_parse_for_room(
    room_id,
    date_str,
    before_hour,
    after_hour=None,
    parse_opts=None,
):
    """
    对当前时间范围内未解析的消息执行解析：
    - 已配置 BOND_QUOTE_API_*：整批 BCCP 经 Agent 编排解析，落库小广告与报价；
    - 未配置：小广告返回明确错误；报价 corpus_type=1 走正则 quote_parser。

    返回 dict: items, queue_remaining, batch_processed。
    """

    parse_opts = parse_opts or {}
    limit = parse_opts.get("limit")
    diagnostics = parse_opts.get("diagnostics")
    model_id = parse_opts.get("model_id")
    model_provider = parse_opts.get("model_provider")
    session_id = parse_opts.get("session_id")
    only_chat_log_id = parse_opts.get("only_chat_log_id")
    try:
        from backend.systems.bond_quote.bond_advertisement import (
            ad_feature_ok,
            ad_integrity_ok,
            apply_merged_context_to_room,
            persist_ad_parse_result,
        )
        from backend.systems.bond_quote.bond_bccp import BCCP_SCHEMA_VERSION
        from backend.systems.bond_quote.bond_llm_config import bond_resolve_parse_model, bond_use_remote_parse
        from backend.systems.bond_quote.remote_parse_client import remote_parse_batch
    except ImportError:
        from systems.bond_quote.bond_advertisement import (
            ad_feature_ok,
            ad_integrity_ok,
            apply_merged_context_to_room,
            persist_ad_parse_result,
        )
        from systems.bond_quote.bond_bccp import BCCP_SCHEMA_VERSION
        from systems.bond_quote.bond_llm_config import bond_resolve_parse_model, bond_use_remote_parse
        from systems.bond_quote.remote_parse_client import remote_parse_batch

    before_time = "%s %02d:00:00" % (date_str, before_hour) if before_hour is not None else None
    after_time = "%s %02d:00:00" % (date_str, after_hour) if after_hour is not None else None
    logs_all = get_unparsed_chat_logs(room_id, before_time=before_time, after_time=after_time)
    logs = sorted(
        [dict(x) for x in logs_all],
        key=lambda x: (str(x.get("speak_time") or ""), int(x.get("corpus_id") or 0), int(x.get("id") or 0)),
    )
    if only_chat_log_id is not None:
        try:
            target_id = int(only_chat_log_id)
            logs = [x for x in logs if int(x.get("id") or 0) == target_id]
        except (TypeError, ValueError):
            logs = []
    if limit is not None:
        try:
            lim = int(limit)
            if lim > 0:
                logs = logs[:lim]
        except (TypeError, ValueError) as exc:
            logger.debug("invalid limit %r: %s", limit, exc)
    tranches = get_room_tranches(room_id)
    default_tranche = tranches[0] if tranches else None
    out = []
    use_remote = bond_use_remote_parse()
    parse_provider, parse_model_id = bond_resolve_parse_model(model_id, model_provider)
    parse_session_id = (session_id or "").strip() or None

    def _record_remote_call(chat_log_id, elapsed_ms, llm_parse_ok=None):
        if not parse_session_id or elapsed_ms is None or chat_log_id is None:
            return
        try:
            record_parse_timing_log(
                "llm_call",
                parse_session_id,
                room_id,
                int(elapsed_ms),
                timing_opts={
                    "date_str": date_str,
                    "chat_log_id": int(chat_log_id),
                    "model_id": parse_model_id,
                    "llm_parse_ok": llm_parse_ok,
                },
            )
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)

    _t_batch = time.perf_counter()
    _bond_parse_svc_log(
        "[bond_quote][parse] batch_start room_id=%s date=%s before_hour=%s "
        "after_hour=%s limit=%s log_count=%s use_remote=%s provider=%s model=%s"
        % (
            room_id,
            date_str,
            before_hour,
            after_hour,
            limit,
            len(logs),
            use_remote,
            parse_provider,
            parse_model_id,
        )
    )
    if diagnostics is not None:
        diagnostics.append(
            {
                "step": "parse_batch",
                "room_id": room_id,
                "limit": limit,
                "log_count": len(logs),
                "use_remote": use_remote,
            }
        )

    def _mark_chat_log(cur_conn, chat_log_id, status_val, clear_parsed_json=False):
        if chat_log_id is None:
            return
        with cur_conn.cursor() as _cur:
            if clear_parsed_json:
                _cur.execute(
                    "UPDATE bond_chat_log SET process_status=%s, parsed_json=NULL WHERE id=%s",
                    (int(status_val), int(chat_log_id)),
                )
            else:
                _cur.execute(
                    "UPDATE bond_chat_log SET process_status=%s WHERE id=%s",
                    (int(status_val), int(chat_log_id)),
                )

    def _emit_for_log(log, success, results, err=None, note=None):
        item = {
            "chat_log_id": log.get("id"),
            "speaker_wxid": (log.get("speaker_wxid") or "").strip(),
            "wx_name": log.get("wx_name"),
            "speak_time": log.get("speak_time"),
            "raw_content": ((log.get("raw_content") or "")[:500]),
            "success": success,
            "error_message": err,
            "parse_results": results or [],
        }
        if note:
            item["parse_note"] = note
        out.append(item)

    if not logs:
        remaining = count_unparsed_chat_logs(room_id, before_time=before_time, after_time=after_time)
        return {"items": [], "queue_remaining": remaining, "batch_processed": 0}

    conn = database_api.get_connection()
    if not conn:
        for log in logs:
            out.append(
                {
                    "chat_log_id": log.get("id"),
                    "speaker_wxid": log.get("speaker_wxid"),
                    "wx_name": log.get("wx_name"),
                    "speak_time": log.get("speak_time"),
                    "raw_content": log.get("raw_content"),
                    "success": False,
                    "error_message": "数据库不可用",
                    "parse_results": [],
                }
            )
        rem = count_unparsed_chat_logs(room_id, before_time=before_time, after_time=after_time)
        return {"items": out, "queue_remaining": rem, "batch_processed": 0}
    try:
        if use_remote:
            batch_messages = []
            skipped_logs = []
            for log in logs:
                wxid = (log.get("speaker_wxid") or "").strip()
                cid = log.get("id")
                corpus_type = int(log.get("corpus_type") or 1)
                raw = log.get("raw_content") or ""

                if corpus_type == 2:
                    if not ad_feature_ok(raw):
                        _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                        conn.commit()
                        _emit_for_log(log, False, [], "未检测到【】内「发行」特征，跳过小广告解析")
                        skipped_logs.append(cid)
                        continue
                    ok_info, missing = ad_integrity_ok(raw)
                    if not ok_info:
                        _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                        conn.commit()
                        _emit_for_log(log, False, [], "语料信息不完整: %s" % ",".join(missing))
                        skipped_logs.append(cid)
                        continue
                if wxid.lower() == "wx_id001" and corpus_type != 2:
                    _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                    conn.commit()
                    _emit_for_log(log, False, [], "簿记账号发言，非报价语料")
                    skipped_logs.append(cid)
                    continue
                batch_messages.append(_log_to_bccp_message(log))

            remote_result = None
            remote_err = None
            remote_ms = 0
            if batch_messages:
                bccp = {
                    "schema_version": BCCP_SCHEMA_VERSION,
                    "bond_context": _build_bond_context_for_room(room_id),
                    "parse_options": {
                        "model_id": parse_model_id,
                        "model_provider": parse_provider,
                        "debug": diagnostics is not None,
                    },
                    "messages": batch_messages,
                }
                t_remote = time.perf_counter()
                try:
                    remote_result = remote_parse_batch(bccp)
                    remote_ms = int((time.perf_counter() - t_remote) * 1000)
                    if diagnostics is not None:
                        diagnostics.append({"step": "remote_parse_batch", "elapsed_ms": remote_ms})
                except Exception as ex:
                    remote_err = str(ex)[:500]
                    remote_ms = int((time.perf_counter() - t_remote) * 1000)
                    for log in logs:
                        if log.get("id") in skipped_logs:
                            continue
                        _mark_chat_log(conn, log.get("id"), 3, clear_parsed_json=True)
                        _emit_for_log(log, False, [], remote_err)
                    conn.commit()

            if remote_result and not remote_err:
                ad_items = (remote_result.get("advertisement") or {}).get("items") or []
                quote_items = (remote_result.get("quotes") or {}).get("items") or remote_result.get("items") or []
                merged_ctx = (remote_result.get("advertisement") or {}).get("merged_context") or remote_result.get(
                    "merged_context"
                )
                if merged_ctx:
                    try:
                        with conn.cursor(pymysql.cursors.DictCursor) as cur:
                            apply_merged_context_to_room(cur, conn, room_id, merged_ctx)
                    except Exception:
                        try:
                            conn.rollback()
                        except Exception as _exc:
                            logger.debug("ignored: %s", _exc)
                ad_by_msg = {}
                for it in ad_items:
                    key = it.get("message_id")
                    if key is not None:
                        ad_by_msg[key] = it
                        ad_by_msg[str(key)] = it

                quote_by_msg = {}
                for it in quote_items:
                    key = it.get("message_id")
                    if key is not None:
                        quote_by_msg[key] = it
                        quote_by_msg[str(key)] = it

                for log in logs:
                    cid = log.get("id")
                    if cid in skipped_logs:
                        continue
                    if any(x.get("chat_log_id") == cid for x in out):
                        continue
                    corpus_type = int(log.get("corpus_type") or 1)

                    if corpus_type == 2:
                        ad_it = ad_by_msg.get(cid) or ad_by_msg.get(str(cid))
                        if not ad_it:
                            _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                            conn.commit()
                            _emit_for_log(log, False, [], "未返回小广告解析结果")
                            continue
                        if ad_it.get("success") and ad_it.get("parse_result"):
                            try:
                                with conn.cursor(pymysql.cursors.DictCursor) as cur:
                                    ok = persist_ad_parse_result(cur, conn, room_id, ad_it.get("parse_result"))
                                if ok:
                                    note_json = json.dumps(
                                        {
                                            "corpus_type": 2,
                                            "ad_parse": True,
                                            "message": "已更新 bond_room / bond_bond_tranche",
                                        },
                                        ensure_ascii=False,
                                    )
                                    with conn.cursor() as cur:
                                        cur.execute(
                                            "UPDATE bond_chat_log SET process_status=2, parsed_json=%s WHERE id=%s",
                                            (note_json, cid),
                                        )
                                    conn.commit()
                                    _record_remote_call(cid, remote_ms, llm_parse_ok=True)
                                    _emit_for_log(log, True, [], None, "小广告解析完成，已更新本群发行与品种表")
                                else:
                                    _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                                    conn.commit()
                                    _record_remote_call(cid, remote_ms, llm_parse_ok=False)
                                    _emit_for_log(log, False, [], "小广告写库失败")
                            except Exception as ex:
                                try:
                                    conn.rollback()
                                except Exception as _exc:
                                    logger.debug("ignored: %s", _exc)
                                _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                                conn.commit()
                                _emit_for_log(log, False, [], str(ex)[:300])
                        else:
                            _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                            conn.commit()
                            _record_remote_call(cid, remote_ms, llm_parse_ok=False)
                            _emit_for_log(log, False, [], ad_it.get("error_message") or "小广告解析失败")
                        continue

                    q_it = quote_by_msg.get(cid) or quote_by_msg.get(str(cid))
                    if not q_it:
                        _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                        conn.commit()
                        _emit_for_log(log, False, [], "未返回报价解析结果")
                        continue
                    rows = list(q_it.get("parse_results") or [])
                    if rows:
                        for r in rows:
                            if not r.get("tranche_name") and default_tranche:
                                r["tranche_name"] = default_tranche
                    try:
                        with conn.cursor(pymysql.cursors.DictCursor) as cur:
                            ok, stored = _persist_quote_rows(cur, conn, cid, rows)
                        if ok and stored:
                            _record_remote_call(cid, remote_ms, llm_parse_ok=True)
                            _emit_for_log(log, True, stored, None)
                        else:
                            _record_remote_call(cid, remote_ms, llm_parse_ok=False)
                            _emit_for_log(log, False, [], q_it.get("error_message") or "无有效申购字段")
                    except Exception as ex:
                        try:
                            conn.rollback()
                        except Exception as _exc:
                            logger.debug("ignored: %s", _exc)
                        _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                        conn.commit()
                        _emit_for_log(log, False, [], str(ex)[:300])
        else:
            for log in logs:
                wxid = (log.get("speaker_wxid") or "").strip()
                cid = log.get("id")
                raw = log.get("raw_content") or ""
                inst_name = (log.get("member_institution") or log.get("institution_name") or "").strip() or None
                corpus_type = int(log.get("corpus_type") or 1)

                if corpus_type == 2:
                    _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                    conn.commit()
                    _emit_for_log(
                        log,
                        False,
                        [],
                        "未配置 BOND_QUOTE_API_*，无法解析小广告",
                    )
                    continue

                if wxid.lower() == "wx_id001":
                    _mark_chat_log(conn, cid, 3, clear_parsed_json=True)
                    conn.commit()
                    _emit_for_log(log, False, [], "簿记账号发言，非报价语料")
                    continue

                success, results = parse_quote_message(raw, speaker_wxid=wxid, institution_name=inst_name)
                if success and results:
                    for r in results:
                        if not r.get("tranche_name") and default_tranche:
                            r["tranche_name"] = default_tranche
                else:
                    results = []
                try:
                    with conn.cursor(pymysql.cursors.DictCursor) as cur:
                        if success and results:
                            ok, stored = _persist_quote_rows(cur, conn, cid, results)
                            _emit_for_log(log, ok, stored, None if ok else "解析失败")
                        else:
                            _mark_chat_log(conn, cid, 3)
                            conn.commit()
                            _emit_for_log(log, False, [], "解析失败")
                except Exception as e:
                    try:
                        conn.rollback()
                    except Exception as _exc:
                        logger.debug("ignored: %s", _exc)
                    _emit_for_log(log, False, [], str(e)[:200])

        _bond_parse_svc_log(
            "[bond_quote][parse] batch_end room_id=%s total_ms=%s out_items=%s"
            % (room_id, int((time.perf_counter() - _t_batch) * 1000), len(out))
        )
        if diagnostics is not None:
            diagnostics.append(
                {
                    "step": "parse_batch_server_total",
                    "room_id": room_id,
                    "elapsed_ms": int((time.perf_counter() - _t_batch) * 1000),
                    "out_items": len(out),
                }
            )
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
    remaining = count_unparsed_chat_logs(room_id, before_time=before_time, after_time=after_time)
    return {
        "items": out,
        "queue_remaining": remaining,
        "batch_processed": len(logs),
    }


def _get_adopted_parse_result_map(room_id):
    """返回 {parse_result_id: final_quote_id}，用于解析结果面板标记「已采纳」。"""
    room_id = (room_id or "").strip()
    if not room_id:
        return {}
    conn = database_api.get_connection()
    if not conn:
        return {}
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT id, last_parse_result_id
                FROM bond_final_quote
                WHERE room_id = %s AND last_parse_result_id IS NOT NULL
                """,
                (room_id,),
            )
            rows = cur.fetchall() or []
        out = {}
        for r in rows:
            pr_id = r.get("last_parse_result_id")
            if pr_id is None:
                continue
            try:
                out[int(pr_id)] = int(r.get("id"))
            except (TypeError, ValueError) as exc:
                logger.debug("skip invalid parse_result_id row %r: %s", r, exc)
                continue
        return out
    except Exception:
        return {}
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_room_parsed_display_items(room_id, before_time=None, after_time=None):
    """
    某群在时间范围内已处理语料（process_status 2/3）的解析展示列表。
    单项结构与 run_parse_for_room 返回的 items 元素一致，供切换群聊时刷新解析结果面板。
    """
    conn = database_api.get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            sql = """
                SELECT c.id, c.speaker_wxid, m.wx_name, c.speak_time, c.raw_content,
                       c.corpus_type, c.process_status, c.parsed_json
                FROM bond_chat_log c
                LEFT JOIN bond_member m ON c.speaker_wxid = m.wxid
                WHERE c.room_id = %s AND c.process_status IN (2, 3)
            """
            params = [room_id]
            if after_time:
                params.append(after_time if isinstance(after_time, datetime) else after_time)
                sql += " AND speak_time > %s"
            if before_time:
                params.append(before_time if isinstance(before_time, datetime) else before_time)
                sql += " AND speak_time <= %s"
            sql += " ORDER BY speak_time ASC, c.id ASC"
            cur.execute(sql, params)
            logs = [dict(r) for r in (cur.fetchall() or [])]
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
    if not logs:
        return []

    log_ids = [lg["id"] for lg in logs if lg.get("id") is not None]
    by_pr = get_parse_results_by_chat_log_ids(log_ids)
    adopted_map = _get_adopted_parse_result_map(room_id)
    out = []
    for log in logs:
        cid = log.get("id")
        status = int(log.get("process_status") or 0)
        corpus_type = int(log.get("corpus_type") or 1)
        note = None
        err_hint = None
        pj_raw = log.get("parsed_json")
        if pj_raw:
            try:
                pj = json.loads(pj_raw) if isinstance(pj_raw, str) else pj_raw
                if isinstance(pj, dict):
                    note = (pj.get("message") or "").strip() or None
                    err_hint = (pj.get("error") or pj.get("skip_reason") or "").strip() or None
            except Exception as _exc:
                logger.debug("ignored: %s", _exc)
        parse_rows = []
        for row in by_pr.get(cid) or []:
            pr = dict(row)
            pr_id = pr.get("id")
            pr["parse_result_id"] = pr_id
            try:
                pr_id_int = int(pr_id) if pr_id is not None else None
            except (TypeError, ValueError):
                pr_id_int = None
            if pr_id_int is not None and pr_id_int in adopted_map:
                pr["adopted"] = True
                pr["final_quote_id"] = adopted_map[pr_id_int]
            else:
                pr["adopted"] = False
                pr["final_quote_id"] = None
            parse_rows.append(pr)

        base = {
            "chat_log_id": cid,
            "speaker_wxid": log.get("speaker_wxid"),
            "wx_name": log.get("wx_name"),
            "speak_time": log.get("speak_time"),
            "raw_content": (log.get("raw_content") or "")[:500],
        }
        if status == 3:
            out.append(
                dict(
                    base,
                    success=False,
                    error_message=(err_hint or "解析失败或已跳过")[:300],
                    parse_results=[],
                )
            )
            continue
        if corpus_type == 2 and not parse_rows:
            out.append(
                dict(
                    base,
                    success=True,
                    error_message=None,
                    parse_note=note or "小广告解析完成，已更新本群发行与品种表",
                    parse_results=[],
                )
            )
            continue
        out.append(
            dict(
                base,
                success=True,
                error_message=None,
                parse_results=parse_rows,
                parse_note=note if (note and not parse_rows) else None,
            )
        )
    return out


def get_parse_results_by_chat_log_ids(chat_log_ids):
    """根据 chat_log_id 列表拉取已存在的解析结果（用于前端展示已解析记录）. chat_log_ids 可为空."""
    if not chat_log_ids:
        return {}
    conn = database_api.get_connection()
    if not conn:
        return {}
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            placeholders = ",".join(["%s"] * len(chat_log_ids))
            cur.execute(
                """
                SELECT id, chat_log_id, bid_seq, account, llm_bid_id, institution_name, tranche_name,
                bid_rate, bid_quantity,
                       volume_raw, limit_ratio, avoid_institution, custom_remark, holding_type, status, original_text
                FROM bond_chat_parse_result
                WHERE chat_log_id IN ("""
                + placeholders
                + """)
                ORDER BY chat_log_id, bid_seq
            """,
                chat_log_ids,
            )
            rows = cur.fetchall() or []
        by_log = {}
        for r in rows:
            cid = r.get("chat_log_id")
            if cid not in by_log:
                by_log[cid] = []
            by_log[cid].append(dict(r))
        return by_log
    except Exception:
        return {}
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_final_quotes(room_id):
    """获取某群的最终报价列表（bond_final_quote），用于右侧表格。报价时间取关联聊天的 speak_time（last_chat_log_id）。"""
    conn = database_api.get_connection()
    if not conn:
        return []
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT q.id, q.room_id, q.tranche_name, q.trader_wxid, q.institution_name, q.account,
                       q.bid_rate, q.bid_quantity, q.volume_raw, q.limit_ratio, q.avoid_institution, q.custom_remark,
                       q.holding_type, q.status, q.original_text, q.last_chat_log_id, q.last_parse_result_id,
                       q.create_time, q.update_time,
                       m.wx_name AS trader_name,
                       c.speak_time AS quote_time
                FROM bond_final_quote q
                LEFT JOIN bond_member m ON q.trader_wxid = m.wxid
                LEFT JOIN bond_chat_log c ON q.last_chat_log_id = c.id
                WHERE q.room_id = %s
                ORDER BY q.update_time DESC, q.id ASC
            """,
                (room_id,),
            )
            rows = cur.fetchall() or []
        return [dict(r) for r in rows]
    except Exception:
        return []
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def _flywheel_json_dumps(obj):
    if obj is None:
        return None
    if isinstance(obj, str):
        return obj

    def _default(obj):
        if isinstance(obj, Decimal):
            return float(obj)
        if isinstance(obj, datetime):
            return obj.strftime("%Y-%m-%d %H:%M:%S")
        return str(obj)

    try:
        return json.dumps(obj, ensure_ascii=False, default=_default)
    except Exception:
        return json.dumps({"repr": str(obj)[:4000]}, ensure_ascii=False)


def get_parse_result_dict(parse_result_id):
    """拉取单条解析结果，供飞轮 model 快照。"""
    if not parse_result_id:
        return None
    try:
        pid = int(parse_result_id)
    except (TypeError, ValueError):
        return None
    conn = database_api.get_connection()
    if not conn:
        return None
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT id, chat_log_id, bid_seq, account, llm_bid_id,
                       institution_name, tranche_name, bid_rate,
                       bid_quantity, volume_raw, limit_ratio,
                       avoid_institution, custom_remark, holding_type,
                       status, original_text
                FROM bond_chat_parse_result WHERE id = %s LIMIT 1
                """,
                (pid,),
            )
            row = cur.fetchone()
        return dict(row) if row else None
    except Exception:
        return None
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def _fetch_chat_raw_by_id(chat_log_id):
    if not chat_log_id:
        return None
    try:
        cid = int(chat_log_id)
    except (TypeError, ValueError):
        return None
    conn = database_api.get_connection()
    if not conn:
        return None
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute("SELECT raw_content FROM bond_chat_log WHERE id = %s LIMIT 1", (cid,))
            row = cur.fetchone()
        if not row:
            return None
        raw = row.get("raw_content") or ""
        return raw[:8000] if len(raw) > 8000 else raw
    except Exception:
        return None
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def record_quote_flywheel_sample(
    room_id,
    sample_polarity,
    action_type,
    sample_opts=None,
):
    """
    写入一条飞轮样本。sample_polarity: 1 正样本 2 反样本。
    action_type: adopt_raw | adopt_edited | reject | final_quote_edit
    """

    sample_opts = sample_opts or {}
    chat_log_id = sample_opts.get("chat_log_id")
    parse_result_id = sample_opts.get("parse_result_id")
    final_quote_id = sample_opts.get("final_quote_id")
    model_obj = sample_opts.get("model_obj")
    human_obj = sample_opts.get("human_obj")
    raw_message = sample_opts.get("raw_message")
    reject_reason = sample_opts.get("reject_reason")
    room_id = (room_id or "").strip()
    if not room_id or sample_polarity not in (1, 2) or not (action_type or "").strip():
        return False
    action_type = (action_type or "").strip()[:32]
    conn = database_api.get_connection()
    if not conn:
        return False
    try:
        cid = int(chat_log_id) if chat_log_id is not None and str(chat_log_id).strip() != "" else None
    except (TypeError, ValueError):
        cid = None
    try:
        pid = int(parse_result_id) if parse_result_id is not None and str(parse_result_id).strip() != "" else None
    except (TypeError, ValueError):
        pid = None
    try:
        fqid = int(final_quote_id) if final_quote_id is not None and str(final_quote_id).strip() != "" else None
    except (TypeError, ValueError):
        fqid = None
    mj = _flywheel_json_dumps(model_obj)
    hj = _flywheel_json_dumps(human_obj)
    rr = (reject_reason or "").strip()[:500] or None
    raw = raw_message
    if raw is None and cid:
        raw = _fetch_chat_raw_by_id(cid)
    if isinstance(raw, str) and len(raw) > 8000:
        raw = raw[:8000]
    _require_demo_db_write()
    try:
        with conn.cursor() as cur:
            cur.execute(
                """
                INSERT INTO bond_quote_flywheel_sample
                (sample_polarity, action_type, room_id, chat_log_id, parse_result_id, final_quote_id,
                 model_json, human_json, raw_message, reject_reason)
                VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
                """,
                (sample_polarity, action_type, room_id, cid, pid, fqid, mj, hj, raw, rr),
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


def record_quote_flywheel_after_adopt(room_id, sample_polarity, action_type, data, final_quote_id):
    """采纳成功后由 API 调用：根据请求体组装 human/model 快照。"""
    if sample_polarity not in (1, 2) or not action_type:
        return False
    chat_log_id = data.get("last_chat_log_id") or data.get("lastChatLogId")
    parse_result_id = data.get("last_parse_result_id") or data.get("lastParseResultId") or data.get("parse_result_id")
    model_obj = data.get("flywheel_model_snapshot")
    if model_obj is None and parse_result_id:
        model_obj = get_parse_result_dict(parse_result_id)
    elif isinstance(model_obj, str):
        try:
            model_obj = json.loads(model_obj)
        except Exception:
            _snap = str(model_obj)
            if len(_snap) > 2000:
                _snap = "".join(list(_snap)[:2000])
            model_obj = {"unparsed_model_snapshot": _snap}
    human_obj = {
        "institution_name": data.get("institution_name") or data.get("institutionName"),
        "tranche_name": data.get("tranche_name") or data.get("trancheName"),
        "trader_wxid": data.get("trader_wxid") or data.get("traderWxid"),
        "account": data.get("account"),
        "bid_rate": data.get("bid_rate"),
        "bid_quantity": data.get("bid_quantity"),
        "volume_raw": data.get("volume_raw"),
        "limit_ratio": data.get("limit_ratio"),
        "avoid_institution": data.get("avoid_institution"),
        "custom_remark": data.get("custom_remark"),
        "holding_type": data.get("holding_type"),
        "status": data.get("status"),
        "original_text": data.get("original_text"),
    }
    raw_message = _fetch_chat_raw_by_id(chat_log_id)
    return record_quote_flywheel_sample(
        room_id,
        sample_polarity,
        action_type,
        sample_opts={
            "chat_log_id": chat_log_id,
            "parse_result_id": parse_result_id,
            "final_quote_id": final_quote_id,
            "model_obj": model_obj,
            "human_obj": human_obj,
            "raw_message": raw_message,
            "reject_reason": None,
        },
    )


def reject_quote_parse_flywheel(room_id, chat_log_id, parse_result_id, reject_reason=None, raw_message=None):
    """拒绝解析结果：记为反样本。"""
    model_obj = get_parse_result_dict(parse_result_id) if parse_result_id else None
    if raw_message is None and chat_log_id:
        raw_message = _fetch_chat_raw_by_id(chat_log_id)
    return record_quote_flywheel_sample(
        room_id,
        2,
        "reject",
        sample_opts={
            "chat_log_id": chat_log_id,
            "parse_result_id": parse_result_id,
            "final_quote_id": None,
            "model_obj": model_obj,
            "human_obj": None,
            "raw_message": raw_message,
            "reject_reason": reject_reason or "",
        },
    )


def get_quote_flywheel_summary():
    """返回 {positive, negative, total}。"""
    conn = database_api.get_connection()
    if not conn:
        return {"positive": 0, "negative": 0, "total": 0}
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT
                    SUM(CASE WHEN sample_polarity = 1 THEN 1 ELSE 0 END) AS positive_cnt,
                    SUM(CASE WHEN sample_polarity = 2 THEN 1 ELSE 0 END) AS negative_cnt,
                    COUNT(*) AS total_cnt
                FROM bond_quote_flywheel_sample
                """
            )
            row = cur.fetchone() or {}
        pos = int(row.get("positive_cnt") or 0)
        neg = int(row.get("negative_cnt") or 0)
        tot = int(row.get("total_cnt") or 0)
        return {"positive": pos, "negative": neg, "total": tot}
    except Exception:
        return {"positive": 0, "negative": 0, "total": 0}
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def list_quote_flywheel_samples(page=1, page_size=20, polarity=None):
    """
    分页列出飞轮样本。polarity: None 全部，1 正，2 反。
    返回 dict: items, total, page, page_size
    """
    try:
        page = max(1, int(page))
    except (TypeError, ValueError):
        page = 1
    try:
        page_size = min(100, max(1, int(page_size)))
    except (TypeError, ValueError):
        page_size = 20
    offset = (page - 1) * page_size
    conn = database_api.get_connection()
    if not conn:
        return {"items": [], "total": 0, "page": page, "page_size": page_size}
    wh_parts = []
    params = []
    if polarity in (1, 2):
        wh_parts.append("sample_polarity = %s")
        params.append(int(polarity))
    wh = (" WHERE " + " AND ".join(wh_parts)) if wh_parts else ""
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute("SELECT COUNT(*) AS c FROM bond_quote_flywheel_sample" + wh, params)
            total = int((cur.fetchone() or {}).get("c") or 0)
            cur.execute(
                "SELECT id, sample_polarity, action_type, room_id, chat_log_id, parse_result_id, final_quote_id, "
                "model_json, human_json, raw_message, reject_reason, create_time "
                "FROM bond_quote_flywheel_sample" + wh + " ORDER BY id DESC LIMIT %s OFFSET %s",
                params + [page_size, offset],
            )
            rows = [dict(r) for r in (cur.fetchall() or [])]
        return {"items": rows, "total": total, "page": page, "page_size": page_size}
    except Exception:
        return {"items": [], "total": 0, "page": page, "page_size": page_size}
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def delete_quote(room_id, quote_id):
    """删除一条最终报价，并同步删除关联的数据飞轮样本（final_quote_id 匹配）。返回 True/False。"""
    conn = database_api.get_connection()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            cur.execute(
                "DELETE FROM bond_quote_flywheel_sample WHERE room_id = %s AND final_quote_id = %s",
                (room_id, quote_id),
            )
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_final_quote WHERE room_id = %s AND id = %s", (room_id, quote_id))
            deleted = cur.rowcount > 0
            conn.commit()
            return deleted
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


def adopt_quote(room_id, tranche_name, trader_wxid, institution_name, **fields):
    """
    采纳一条报价（改单覆盖）：同人、同券、同机构再次采纳时 UPDATE 覆盖原最终报价，否则 INSERT。
    唯一键：(room_id, tranche_name, trader_wxid, institution_name)。
    fields: account, bid_rate, bid_quantity, volume_raw, limit_ratio,
    avoid_institution, custom_remark, holding_type, status, original_text,
    last_chat_log_id, last_parse_result_id
    """
    _require_demo_db_write()
    conn = database_api.get_connection()
    if not conn:
        return None
    tranche_name = (tranche_name or "").strip() or None
    trader_wxid = (trader_wxid or "").strip() or None
    # 允许机构名为空（语料未提及机构时与解析结果一致，唯一键中 institution 为空字符串）
    institution_name = (institution_name if institution_name is not None else "").strip()
    if not tranche_name or not trader_wxid:
        return None
    allowed = (
        "account",
        "bid_rate",
        "bid_quantity",
        "volume_raw",
        "limit_ratio",
        "avoid_institution",
        "custom_remark",
        "holding_type",
        "status",
        "original_text",
        "last_chat_log_id",
        "last_parse_result_id",
    )
    row = {k: v for k, v in fields.items() if k in allowed}
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                "SELECT id FROM bond_final_quote WHERE room_id = %s "
                "AND tranche_name = %s AND trader_wxid = %s AND institution_name = %s",
                (room_id, tranche_name, trader_wxid, institution_name),
            )
            existing = cur.fetchone()
        with conn.cursor() as cur:
            if existing:
                sets = []
                params = []
                for k, v in row.items():
                    sets.append("`%s` = %%s" % k)
                    params.append(v)
                if not sets:
                    return existing.get("id")
                params.append(existing["id"])
                _require_demo_db_write()
                cur.execute("UPDATE bond_final_quote SET " + ", ".join(sets) + " WHERE id = %s", params)
                conn.commit()
                return existing["id"]
            else:
                cols = ["room_id", "tranche_name", "trader_wxid", "institution_name"] + list(row.keys())
                vals = [room_id, tranche_name, trader_wxid, institution_name] + [row.get(k) for k in row]
                placeholders = ", ".join(["%s"] * len(cols))
                _require_demo_db_write()
                cur.execute(
                    "INSERT INTO bond_final_quote (" + ", ".join(cols) + ") VALUES (" + placeholders + ")", vals
                )
                conn.commit()
                return cur.lastrowid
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


def record_parse_timing_log(
    run_type,
    session_id,
    room_id,
    elapsed_ms,
    timing_opts=None,
):
    """记录解析耗时：llm_call=单次大模型 HTTP 调用；llm_parse_ok 仅用于 llm_call 的成功率统计。"""

    timing_opts = timing_opts or {}
    date_str = timing_opts.get("date_str")
    batch_no = timing_opts.get("batch_no")
    logs_processed = timing_opts.get("logs_processed", 0)
    queue_remaining = timing_opts.get("queue_remaining")
    model_id = timing_opts.get("model_id")
    chat_log_id = timing_opts.get("chat_log_id")
    llm_parse_ok = timing_opts.get("llm_parse_ok")
    if not session_id or not room_id or elapsed_ms is None:
        return False
    run_type = (run_type or "").strip().lower()
    if run_type not in ("batch", "session", "llm_call"):
        return False
    try:
        from backend.systems.bond_quote.bond_llm_config import bond_resolve_parse_model
    except ImportError:
        from systems.bond_quote.bond_llm_config import bond_resolve_parse_model
    _, model_id = bond_resolve_parse_model(model_id)
    ok_val = None
    if run_type == "llm_call" and llm_parse_ok is not None:
        ok_val = 1 if llm_parse_ok else 0
    conn = database_api.get_connection()
    if not conn:
        return False
    try:
        with conn.cursor() as cur:
            inserted = False
            if ok_val is not None:
                try:
                    cur.execute(
                        """
                        INSERT INTO bond_parse_timing_log
                        (run_type, session_id, room_id, model_id, date_str, batch_no, logs_processed,
                         elapsed_ms, queue_remaining, chat_log_id, llm_parse_ok)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                        """,
                        (
                            run_type,
                            str(session_id)[:64],
                            str(room_id)[:64],
                            str(model_id)[:64],
                            (date_str or "")[:16] or None,
                            int(batch_no) if batch_no is not None else None,
                            int(logs_processed or 0),
                            int(elapsed_ms),
                            int(queue_remaining) if queue_remaining is not None else None,
                            int(chat_log_id) if chat_log_id is not None else None,
                            ok_val,
                        ),
                    )
                    inserted = True
                except Exception as _exc:
                    logger.debug("ignored: %s", _exc)
            if not inserted:
                try:
                    cur.execute(
                        """
                        INSERT INTO bond_parse_timing_log
                        (run_type, session_id, room_id, model_id, date_str,
                         batch_no, logs_processed, elapsed_ms,
                         queue_remaining, chat_log_id)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                        """,
                        (
                            run_type,
                            str(session_id)[:64],
                            str(room_id)[:64],
                            str(model_id)[:64],
                            (date_str or "")[:16] or None,
                            int(batch_no) if batch_no is not None else None,
                            int(logs_processed or 0),
                            int(elapsed_ms),
                            int(queue_remaining) if queue_remaining is not None else None,
                            int(chat_log_id) if chat_log_id is not None else None,
                        ),
                    )
                    inserted = True
                except Exception:
                    cur.execute(
                        """
                        INSERT INTO bond_parse_timing_log
                        (run_type, session_id, room_id, model_id, date_str,
                         batch_no, logs_processed, elapsed_ms, queue_remaining)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)
                        """,
                        (
                            run_type,
                            str(session_id)[:64],
                            str(room_id)[:64],
                            str(model_id)[:64],
                            (date_str or "")[:16] or None,
                            int(chat_log_id)
                            if chat_log_id is not None and run_type == "llm_call"
                            else (int(batch_no) if batch_no is not None else None),
                            int(logs_processed or 0),
                            int(elapsed_ms),
                            int(queue_remaining) if queue_remaining is not None else None,
                        ),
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


def get_parse_timing_stats():
    """
    解析耗时汇总：按 run_type=llm_call 统计每次大模型调用；
    by_model 为各模型调用次数与 min/max/avg 耗时。
    """
    try:
        from backend.systems.bond_quote.bond_llm_config import BOND_PARSE_MODEL_IDS
    except ImportError:
        from systems.bond_quote.bond_llm_config import BOND_PARSE_MODEL_IDS
    empty = {
        "llm_call": {"count": 0, "min_ms": 0, "max_ms": 0, "avg_ms": 0},
        "session": {"count": 0, "min_ms": 0, "max_ms": 0, "avg_ms": 0},
        "by_model": [],
        "model_choices": list(BOND_PARSE_MODEL_IDS),
        "recent_llm_calls": [],
    }
    conn = database_api.get_connection()
    if not conn:
        return empty
    try:
        out = dict(empty)
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT COUNT(*) AS c,
                       COALESCE(MIN(elapsed_ms), 0) AS min_ms,
                       COALESCE(MAX(elapsed_ms), 0) AS max_ms,
                       COALESCE(AVG(elapsed_ms), 0) AS avg_ms
                FROM bond_parse_timing_log WHERE run_type = 'llm_call'
                """
            )
            row = cur.fetchone() or {}
            llm_agg = {
                "count": int(row.get("c") or 0),
                "min_ms": int(row.get("min_ms") or 0),
                "max_ms": int(row.get("max_ms") or 0),
                "avg_ms": int(float(row.get("avg_ms") or 0)),
            }
            out["llm_call"] = llm_agg
            out["session"] = llm_agg
            cur.execute(
                """
                SELECT COALESCE(NULLIF(TRIM(model_id), ''), 'unknown') AS model_id,
                       COUNT(*) AS c,
                       COALESCE(MIN(elapsed_ms), 0) AS min_ms,
                       COALESCE(MAX(elapsed_ms), 0) AS max_ms,
                       COALESCE(AVG(elapsed_ms), 0) AS avg_ms
                FROM bond_parse_timing_log
                WHERE run_type = 'llm_call'
                GROUP BY COALESCE(NULLIF(TRIM(model_id), ''), 'unknown')
                ORDER BY c DESC
                """
            )
            by_model = []
            for r in cur.fetchall() or []:
                by_model.append(
                    {
                        "model_id": r.get("model_id") or "unknown",
                        "count": int(r.get("c") or 0),
                        "min_ms": int(r.get("min_ms") or 0),
                        "max_ms": int(r.get("max_ms") or 0),
                        "avg_ms": int(float(r.get("avg_ms") or 0)),
                    }
                )
            out["by_model"] = by_model
            try:
                cur.execute(
                    """
                    SELECT id, session_id, room_id, model_id, chat_log_id, elapsed_ms, create_time
                    FROM bond_parse_timing_log
                    WHERE run_type = 'llm_call'
                    ORDER BY id DESC LIMIT 30
                    """
                )
            except Exception:
                cur.execute(
                    """
                    SELECT id, session_id, room_id, model_id, batch_no AS chat_log_id, elapsed_ms, create_time
                    FROM bond_parse_timing_log
                    WHERE run_type = 'llm_call'
                    ORDER BY id DESC LIMIT 30
                    """
                )
            recent = []
            for r in cur.fetchall() or []:
                recent.append(dict(r))
            out["recent_llm_calls"] = recent
            out["recent_sessions"] = recent
        return out
    except Exception as e:
        _bond_parse_svc_log("[bond_quote][parse_stats] query failed: %s" % e)
        return empty
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def get_parse_success_stats():
    """
    解析成功率：仅读 bond_parse_timing_log.llm_parse_ok（写入时固化，与 process_status 割裂）。
    成功=1（大模型返回且解析出有效内容）；失败=0；未归类=NULL（升级前历史记录）。
    """
    try:
        from backend.systems.bond_quote.bond_llm_config import BOND_PARSE_MODEL_IDS
    except ImportError:
        from systems.bond_quote.bond_llm_config import BOND_PARSE_MODEL_IDS

    empty = {
        "total_calls": 0,
        "success": 0,
        "failure": 0,
        "unknown": 0,
        "success_rate": None,
        "by_model": [],
        "model_choices": list(BOND_PARSE_MODEL_IDS),
    }
    conn = database_api.get_connection()
    if not conn:
        return empty
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            cur.execute(
                """
                SELECT
                    COUNT(*) AS total,
                    SUM(CASE WHEN llm_parse_ok = 1 THEN 1 ELSE 0 END) AS success_cnt,
                    SUM(CASE WHEN llm_parse_ok = 0 THEN 1 ELSE 0 END) AS fail_cnt,
                    SUM(CASE WHEN llm_parse_ok IS NULL THEN 1 ELSE 0 END) AS unknown_cnt
                FROM bond_parse_timing_log
                WHERE run_type = 'llm_call' AND chat_log_id IS NOT NULL
                """
            )
            row = cur.fetchone() or {}
            total = int(row.get("total") or 0)
            success = int(row.get("success_cnt") or 0)
            failure = int(row.get("fail_cnt") or 0)
            unknown = int(row.get("unknown_cnt") or 0)
            rated_total = success + failure
            rate = round(100.0 * success / rated_total, 1) if rated_total > 0 else None

            cur.execute(
                """
                SELECT COALESCE(NULLIF(TRIM(model_id), ''), 'unknown') AS model_id,
                    COUNT(*) AS total,
                    SUM(CASE WHEN llm_parse_ok = 1 THEN 1 ELSE 0 END) AS success_cnt,
                    SUM(CASE WHEN llm_parse_ok = 0 THEN 1 ELSE 0 END) AS fail_cnt
                FROM bond_parse_timing_log
                WHERE run_type = 'llm_call' AND chat_log_id IS NOT NULL
                GROUP BY COALESCE(NULLIF(TRIM(model_id), ''), 'unknown')
                ORDER BY total DESC
                """
            )
            by_model = []
            for r in cur.fetchall() or []:
                t = int(r.get("total") or 0)
                s = int(r.get("success_cnt") or 0)
                f = int(r.get("fail_cnt") or 0)
                rated = s + f
                by_model.append(
                    {
                        "model_id": r.get("model_id") or "unknown",
                        "total_calls": t,
                        "success": s,
                        "failure": f,
                        "success_rate": round(100.0 * s / rated, 1) if rated > 0 else None,
                    }
                )
        return {
            "total_calls": total,
            "success": success,
            "failure": failure,
            "unknown": unknown,
            "success_rate": rate,
            "by_model": by_model,
            "model_choices": list(BOND_PARSE_MODEL_IDS),
        }
    except Exception as e:
        _bond_parse_svc_log("[bond_quote][parse_success_stats] query failed: %s" % e)
        return empty
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def _clear_llm_call_timing_log():
    """删除 bond_parse_timing_log 中 run_type=llm_call 记录（耗时页与成功率页共用数据源）。"""
    conn = database_api.get_connection()
    if not conn:
        return False, "数据库不可用"
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_parse_timing_log WHERE run_type = 'llm_call'")
            conn.commit()
        return True, ""
    except Exception as e:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False, str(e)[:200]
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def clear_parse_timing_stats():
    """仅清空解析耗时统计（数据飞轮「解析耗时」页「清空耗时数据」）。"""
    ok, err = _clear_llm_call_timing_log()
    if not ok:
        return False, err or "清空失败"
    return True, "已清空大模型解析耗时统计"


def clear_parse_success_stats():
    """仅清空解析成功率统计（数据飞轮「解析成功率」页「清空成功率统计」）。"""
    ok, err = _clear_llm_call_timing_log()
    if not ok:
        return False, err or "清空失败"
    return True, "已清空解析成功率统计"


def reset_room_dynamic_demo(room_id):
    """
    动态演示开始前：仅重置当前群的解析态（语料未处理、删解析结果/采纳/品种/飞轮样本、清空发行信息字段）。
    不改动其它群；不重置全库 bond_parse_timing_log。
    """
    room_id = (room_id or "").strip()
    if not room_id:
        return False, "缺少 room_id"
    conn = database_api.get_connection()
    if not conn:
        return False, "数据库不可用"
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_final_quote WHERE room_id = %s", (room_id,))
            cur.execute(
                """
                DELETE r FROM bond_chat_parse_result r
                INNER JOIN bond_chat_log c ON c.id = r.chat_log_id
                WHERE c.room_id = %s
                """,
                (room_id,),
            )
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_quote_flywheel_sample WHERE room_id = %s", (room_id,))
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_bond_tranche WHERE room_id = %s", (room_id,))
            cur.execute(
                """
                UPDATE bond_room SET
                    issue_code = NULL, issuer_name = NULL, credit_rating = NULL,
                    issue_scale = NULL, payment_date = NULL, bookrunner = NULL,
                    issue_date = NULL, issue_id = NULL
                WHERE room_id = %s
                """,
                (room_id,),
            )
            cur.execute(
                "UPDATE bond_chat_log SET process_status = 0, parsed_json = NULL WHERE room_id = %s",
                (room_id,),
            )
            conn.commit()
        msg = "已重置当前群的演示解析状态，可开始动态演示。"
        return True, msg
    except Exception as e:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False, str(e)[:200]
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)


def reset_bond_demo():
    """
    恢复初始化：与 sql/init_bond_all.sql 灌库后的演示态一致。
    - 删除：飞轮样本、解析明细、最终采纳报价、债券品种行（不含 bond_parse_timing_log）；
    - 清空 bond_room 中由小广告解析写入的发行要素；
    - bond_chat_log：process_status=0、parsed_json 清空，corpus_type 与初始化脚本一致
     （全表先置 1，再将簿记首条 wx_id001 & corpus_id=0 标为 2）。
    返回 (True, message) 或 (False, error_message)。
    """
    conn = database_api.get_connection()
    if not conn:
        return False, "数据库不可用"
    try:
        with conn.cursor() as cur:
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_quote_flywheel_sample")
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_chat_parse_result")
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_final_quote")
            _require_demo_db_write()
            cur.execute("DELETE FROM bond_bond_tranche")
            cur.execute(
                """
                UPDATE bond_room SET
                    issue_code = NULL, issuer_name = NULL, credit_rating = NULL,
                    issue_scale = NULL, payment_date = NULL, bookrunner = NULL,
                    issue_date = NULL, issue_id = NULL
                """
            )
            _require_demo_db_write()
            cur.execute("UPDATE bond_chat_log SET process_status = 0, parsed_json = NULL")
            _require_demo_db_write()
            cur.execute("UPDATE bond_chat_log SET corpus_type = 1")
            cur.execute(
                "UPDATE bond_chat_log SET corpus_type = 2 WHERE speaker_wxid = %s AND corpus_id = 0",
                ("wx_id001",),
            )
            conn.commit()
        msg = "已恢复初始化：解析结果、采纳报价、飞轮样本、发行信息与债券品种已清空，聊天记录已恢复未解析（数据飞轮中的解析耗时与成功率统计未改动，请在对应页签单独清空）。"
        return True, msg
    except Exception as e:
        try:
            conn.rollback()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
        return False, str(e)[:200]
    finally:
        try:
            conn.close()
        except Exception as _exc:
            logger.debug("ignored: %s", _exc)
