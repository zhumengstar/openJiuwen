"""从 sql/init_bond_all.sql 按 room 导出 Skills 测试用 Excel（BCCP 列格式）。"""

from __future__ import annotations

import logging
import re
from pathlib import Path

import pandas as pd

logger = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parents[1]
SQL_PATH = ROOT / "sql" / "init_bond_all.sql"
OUT_DIR = ROOT / "skills" / "test_export" / "excel"

COLUMNS = [
    "message_id",
    "corpus_id",
    "corpus_type",
    "speaker_id",
    "speaker_name",
    "institution_name",
    "speak_time",
    "raw_content",
]

AD_ID_RE = re.compile(
    r"UPDATE\s+`bond_chat_log`\s+SET\s+`corpus_type`\s*=\s*2\s+WHERE\s+`id`\s+IN\s*\(([^)]+)\)",
    re.I,
)
ROOM_INSERT_RE = re.compile(
    r"\(\d+,\s*'(room\d+)',\s*'((?:[^'\\]|\\.)*)'",
)
MEMBER_INSERT_RE = re.compile(
    r"\(\d+,\s*'(wx_id\d+)',\s*'((?:[^'\\]|\\.)*)'",
)


def _parse_sql_tuple(inner: str) -> list:
    """解析 INSERT 中单行 (...) 内的字段（支持引号内逗号、换行）。"""
    values = []
    i = 0
    n = len(inner)
    while i < n:
        while i < n and inner[i] in " \t\r\n,":
            i += 1
        if i >= n:
            break
        if inner[i] == "'":
            i += 1
            buf = []
            while i < n:
                ch = inner[i]
                if ch == "'":
                    if i + 1 < n and inner[i + 1] == "'":
                        buf.append("'")
                        i += 2
                    else:
                        i += 1
                        break
                else:
                    buf.append(ch)
                    i += 1
            values.append("".join(buf))
        elif inner[i: i + 4].upper() == "NULL":
            values.append(None)
            i += 4
        else:
            j = i
            while j < n and inner[j] != ",":
                j += 1
            values.append(inner[i:j].strip())
            i = j
    return values


def _extract_tuples_from_values_block(block: str) -> list[str]:
    """从 VALUES 块拆出每条 (...) 记录。"""
    tuples = []
    depth = 0
    start = None
    in_str = False
    i = 0
    while i < len(block):
        ch = block[i]
        if in_str:
            if ch == "'":
                if i + 1 < len(block) and block[i + 1] == "'":
                    i += 2
                    continue
                in_str = False
            i += 1
            continue
        if ch == "'":
            in_str = True
            i += 1
            continue
        if ch == "(":
            if depth == 0:
                start = i
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0 and start is not None:
                tuples.append(block[start: i + 1])
                start = None
        i += 1
    return tuples


def _load_sql_text() -> str:
    return SQL_PATH.read_text(encoding="utf-8")


def _parse_ad_ids(sql: str) -> set[int]:
    m = AD_ID_RE.search(sql)
    if not m:
        return set()
    return {int(x.strip()) for x in m.group(1).split(",") if x.strip().isdigit()}


def _parse_rooms(sql: str) -> dict[str, str]:
    """room_id -> room_name"""
    rooms = {}
    idx = sql.find("INSERT INTO `bond_room`")
    if idx < 0:
        return rooms
    chunk = sql[idx: idx + 12000]
    for m in ROOM_INSERT_RE.finditer(chunk):
        rooms[m.group(1)] = m.group(2).replace("\\'", "'")
    return rooms


def _parse_members(sql: str) -> dict[str, str]:
    """wxid -> wx_name"""
    members = {}
    idx = sql.find("INSERT INTO `bond_member`")
    if idx < 0:
        return members
    end = sql.find("INSERT INTO `bond_room_member`", idx)
    chunk = sql[idx: end if end > 0 else idx + 8000]
    for m in MEMBER_INSERT_RE.finditer(chunk):
        members[m.group(1)] = m.group(2).replace("\\'", "'")
    return members


def _parse_chat_logs(sql: str, ad_ids: set[int], members: dict[str, str]) -> dict[str, list[dict]]:
    """room_id -> rows for excel"""
    by_room: dict[str, list[dict]] = {}
    marker = "INSERT INTO `bond_chat_log`"
    pos = 0
    while True:
        idx = sql.find(marker, pos)
        if idx < 0:
            break
        vals_idx = sql.find("VALUES", idx)
        if vals_idx < 0:
            break
        semi = sql.find(";", vals_idx)
        if semi < 0:
            break
        block = sql[vals_idx + 6: semi]
        for tup in _extract_tuples_from_values_block(block):
            inner = tup[1:-1]
            fields = _parse_sql_tuple(inner)
            if len(fields) < 6:
                continue
            try:
                row_id = int(fields[0])
            except (TypeError, ValueError):
                continue
            room_id = (fields[1] or "").strip()
            try:
                corpus_id = int(fields[2])
            except (TypeError, ValueError):
                continue
            speaker_id = (fields[3] or "").strip()
            speak_time = (fields[4] or "").strip()
            raw_content = fields[5] or ""
            if row_id in ad_ids:
                corpus_label = "小广告"
            else:
                corpus_label = "报价"
            by_room.setdefault(room_id, []).append(
                {
                    "message_id": "m-%s-%s" % (room_id, corpus_id),
                    "corpus_id": corpus_id,
                    "corpus_type": corpus_label,
                    "speaker_id": speaker_id,
                    "speaker_name": members.get(speaker_id, ""),
                    "institution_name": "",
                    "speak_time": speak_time,
                    "raw_content": raw_content,
                    "_sort": (speak_time, corpus_id),
                }
            )
        pos = semi + 1
    for room_id in by_room:
        by_room[room_id].sort(key=lambda x: x["_sort"])
        for r in by_room[room_id]:
            del r["_sort"]
    return by_room


def _safe_filename(room_id: str, room_name: str) -> str:
    name = re.sub(r'[\\/:*?"<>|]', "_", (room_name or room_id)).strip()
    name = name[:60] if len(name) > 60 else name
    return "%s_%s.xlsx" % (room_id, name or "room")


def main():
    if not SQL_PATH.is_file():
        raise SystemExit("未找到 %s" % SQL_PATH)
    sql = _load_sql_text()
    ad_ids = _parse_ad_ids(sql)
    rooms = _parse_rooms(sql)
    members = _parse_members(sql)
    chats = _parse_chat_logs(sql, ad_ids, members)

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    manifest = []
    for room_id in sorted(rooms.keys(), key=lambda x: int(x.replace("room", "") or 0)):
        rows = chats.get(room_id, [])
        if not rows:
            logger.info("%s", "跳过 %s（无聊天记录）" % room_id)
            continue
        room_name = rooms.get(room_id, room_id)
        fname = _safe_filename(room_id, room_name)
        path = OUT_DIR / fname
        pd.DataFrame(rows, columns=COLUMNS).to_excel(path, index=False, engine="openpyxl")
        manifest.append(
            {
                "room_id": room_id,
                "room_name": room_name,
                "file": fname,
                "message_count": len(rows),
            }
        )
        logger.info("%s", "OK %s -> %s (%d 条)" % (room_id, fname, len(rows)))

    pd.DataFrame(manifest).to_excel(OUT_DIR / "_manifest.xlsx", index=False, engine="openpyxl")
    logger.info("%s", "清单: %s (%d 个房间)" % (OUT_DIR / "_manifest.xlsx", len(manifest)))


if __name__ == "__main__":
    main()
