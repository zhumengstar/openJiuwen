"""
小广告语料工具：校验/拼接语料、写库（无LLM）。
小广告 LLM 解析仅在解析服务执行。
"""

import re
from datetime import datetime

try:
    from .utils import clean_tranche_name
except ImportError:
    try:
        from systems.bond_quote.utils import clean_tranche_name
    except ImportError:
        pass


def _require_demo_db_write():
    """仅允许本地演示库写操作；未显式授权则拒绝，防止误连生产。"""
    import os

    if (os.getenv("BOND_ALLOW_DEMO_DB_WRITE") or "").strip() not in ("1", "true", "TRUE", "yes"):
        raise RuntimeError("拒绝写库：请设置 BOND_ALLOW_DEMO_DB_WRITE=1，并确认 DB_* 仅指向本地 dryrun/演示库。")


class BondAdvertisementParser:
    """已废弃：请使用解析服务（BOND_PARSE_UPSTREAM）。"""

    def __init__(self, *args, **kwargs):
        raise NotImplementedError("小广告 LLM 解析已迁移至服务，请配置 BOND_QUOTE_API_*")


def persist_ad_parse_result(cursor, connection, room_id, parsed):
    """
    将结构化小广告 parse_result 写入 bond_room / bond_bond_tranche。
    成功返回 True。
    """
    if not parsed or not isinstance(parsed, dict):
        return False

    issue_code = parsed.get("issue_code") or room_id
    issuer_name = parsed.get("issuer_name") or ""
    credit_rating = parsed.get("credit_rating") or ""
    issue_scale = parsed.get("issue_scale") or ""
    bookrunner = parsed.get("bookrunner") or ""
    issue_date_str = parsed.get("issue_date") or ""
    tranches = parsed.get("tranches") or []

    issue_date_val = None
    if issue_date_str:
        try:
            issue_date_val = datetime.strptime(str(issue_date_str)[:10], "%Y-%m-%d").date()
        except ValueError:
            issue_date_val = None

    _require_demo_db_write()
    cursor.execute("DELETE FROM bond_bond_tranche WHERE room_id = %s", (room_id,))
    cursor.execute(
        """
        UPDATE bond_room SET issue_code=%s, issuer_name=%s, credit_rating=%s, issue_scale=%s,
               issue_date=%s, bookrunner=%s, update_time=CURRENT_TIMESTAMP
        WHERE room_id=%s
        """,
        (issue_code, issuer_name, credit_rating, issue_scale, issue_date_val, bookrunner, room_id),
    )
    if tranches:
        for t in tranches:
            if not isinstance(t, dict):
                continue
            cursor.execute(
                """
                INSERT INTO bond_bond_tranche
                (room_id, tranche_name, bond_code, term, rate_range, credit_enhancement, sort_order)
                VALUES (%s,%s,%s,%s,%s,%s,%s)
                """,
                (
                    room_id,
                    t.get("tranche_name"),
                    t.get("bond_code"),
                    t.get("term"),
                    t.get("rate_range"),
                    t.get("credit_enhancement"),
                    t.get("sort_order"),
                ),
            )
    connection.commit()
    return True


def apply_merged_context_to_room(cursor, connection, room_id, merged_context):
    """从 merged_context 更新 bond_room / bond_bond_tranche。"""
    if not merged_context or not isinstance(merged_context, dict):
        return False
    room = merged_context.get("room") or {}
    parsed = {
        "issue_code": room.get("issue_code") or merged_context.get("issue_code") or room_id,
        "issuer_name": room.get("issuer_name") or merged_context.get("issuer"),
        "credit_rating": room.get("credit_rating"),
        "issue_scale": room.get("issue_scale"),
        "issue_date": room.get("issue_date"),
        "bookrunner": room.get("bookrunner"),
        "tranches": merged_context.get("tranches") or [],
    }
    if not any(parsed.get(k) for k in ("issuer_name", "issue_scale", "tranches")):
        return False
    return persist_ad_parse_result(cursor, connection, room_id, parsed)


def concat_ad_chat_corpus(cursor, room_id, speaker_wxid, chat_log_id):
    """按 speak_time 拼接至当前条为止的同发言人 raw_content。"""
    cursor.execute(
        """
        SELECT raw_content FROM bond_chat_log
        WHERE room_id = %s AND speaker_wxid = %s
          AND speak_time <= (SELECT speak_time FROM bond_chat_log WHERE id = %s LIMIT 1)
        ORDER BY speak_time ASC
        """,
        (room_id, speaker_wxid, chat_log_id),
    )
    rows = cursor.fetchall() or []
    lines = []
    for r in rows:
        if isinstance(r, dict):
            lines.append((r.get("raw_content") or "").strip())
        else:
            lines.append((r[0] or "").strip())
    return "\n".join([x for x in lines if x])


def ad_feature_ok(text):
    if "【" not in text or "】" not in text:
        return False
    for block in re.findall(r"【(.*?)】", text, re.DOTALL):
        if "发行" in block:
            return True
    return False


def ad_integrity_ok(text):
    missing = []
    if not re.search(r"(公司|集团|银行|证券|保险|信托)", text):
        missing.append("issuer_name")
    if not re.search(r"(品种|债券|\d{2}[A-Za-z0-9]{2,10}\d{2})", text):
        missing.append("tranche_name")
    return not missing, missing
