"""从脱敏后的群语料 Excel 生成 init_bond_all.sql 的 INSERT 段。

用法：
  python scripts/generate_init_from_refs.py --xlsx path/to/demo_corpus.xlsx
输出（已 gitignore）：sql/_generated_seed.sql
"""

from __future__ import annotations

import argparse
import logging
import random
import re
from collections import OrderedDict
from datetime import date, datetime, time, timedelta
from pathlib import Path

import openpyxl

logger = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parents[1]
OUT_SQL_FRAGMENT = ROOT / "sql" / "_generated_seed.sql"

BOOKRUNNER_WXID = "wx_id001"
BOOKRUNNER_NAME = "客户甲"

# 脱敏占位名池（≥80，按 Excel 发言人 key 稳定分配；勿用像真中文姓名）
FICTIONAL_NAMES = [f"客户{i:03d}" for i in range(1, 89)]

ROOM_MARKER_RE = re.compile(r"(?:群\s*\d+\s*)?(a\d+)", re.I)
AD_PATTERNS = (
    "【竞争性销售",
    "【XX联营证券",
    "【XX证券联营",
    "【25",
    "【24",
    "牵头",
    "私募债",
    "小公募",
    "公司债",
    "非公开发行",
    "簿记时间",
)


def normalize_text(s) -> str:
    if s is None:
        return ""
    return str(s).replace("\u2005", " ").replace("\r\n", "\n").replace("\r", "\n").strip()


def marker_to_room_id(marker: str) -> str:
    m = re.search(r"a(\d+)", marker, re.I)
    if not m:
        raise ValueError(f"invalid marker: {marker}")
    return f"room{int(m.group(1)):03d}"


def is_ad_content(text: str) -> bool:
    t = text or ""
    if len(t) < 40:
        return False
    return any(p in t for p in AD_PATTERNS) or ("发行" in t and ("亿元" in t or "亿" in t or "品种" in t))


def parse_excel_rows(xlsx: Path) -> dict[str, list[dict]]:
    """room_id -> [{excel_speaker, speak_time|None, raw_content, has_excel_time}, ...]"""
    wb = openpyxl.load_workbook(xlsx, read_only=True, data_only=True)
    ws = wb[wb.sheetnames[0]]
    rooms: dict[str, list[dict]] = OrderedDict()
    current_room: str | None = None

    for i, row in enumerate(ws.iter_rows(values_only=True)):
        if i == 0:
            continue
        speaker, d, t, content = (row + (None,) * 4)[:4]
        content_n = normalize_text(content)
        speaker_key = normalize_text(speaker)  # Excel 原始 key，用于稳定映射

        if not content_n and not speaker_key:
            continue

        if not speaker_key and content_n:
            m = ROOM_MARKER_RE.search(content_n)
            if m:
                current_room = marker_to_room_id(m.group(1))
                rooms.setdefault(current_room, [])
                continue

        if not current_room or not content_n:
            continue

        has_excel_time = d is not None and t is not None
        speak_time = None
        if has_excel_time:
            speak_time = excel_datetime(d, t)

        rooms[current_room].append(
            {
                "excel_speaker": speaker_key,
                "speak_time": speak_time,
                "has_excel_time": has_excel_time,
                "raw_content": content_n,
            }
        )
    wb.close()
    return rooms


def excel_datetime(d, t) -> str:
    if isinstance(d, datetime):
        day = d.date()
    elif isinstance(d, date):
        day = d
    else:
        s = str(d).strip()
        if len(s) == 8 and s.isdigit():
            day = date(int(s[:4]), int(s[4:6]), int(s[6:8]))
        else:
            day = date(2025, 12, 9)
    if isinstance(t, time):
        tm = t
    elif isinstance(t, datetime):
        tm = t.time()
    else:
        tm = time(10, 0, 0)
    return datetime.combine(day, tm).strftime("%Y-%m-%d %H:%M:%S")


def assign_fictional_identities(
    all_rooms: dict[str, list[dict]],
) -> tuple[dict[str, str], dict[str, str]]:
    """Excel 发言人 key -> 虚构 wxid / 虚构中文名。

    全局稳定；不包含簿记客户甲（首条单独 wx_id001）。
    """
    keys = set()
    for msgs in all_rooms.values():
        for m in msgs[1:]:  # 跳过每房首条
            k = m["excel_speaker"]
            if k:
                keys.add(k)
        # 首条若有发言人（a16+）也纳入映射池，但发言时仍用 wx_id001
        if msgs and msgs[0]["excel_speaker"]:
            keys.add(msgs[0]["excel_speaker"])

    sorted_keys = sorted(keys, key=lambda x: x.lower())
    excel_to_wxid: dict[str, str] = {}
    excel_to_name: dict[str, str] = {}
    idx = 2
    name_i = 0
    for key in sorted_keys:
        excel_to_wxid[key] = f"wx_id{idx:03d}"
        excel_to_name[key] = FICTIONAL_NAMES[name_i % len(FICTIONAL_NAMES)]
        name_i += 1
        idx += 1
    return excel_to_wxid, excel_to_name


def simulate_times_for_room(room_id: str, msgs: list[dict], rng: random.Random) -> None:
    """a1~a15 等无 Excel 时间的房间：10:00~16:00 单调递增（固定种子）。"""
    room_num = int(room_id.replace("room", ""))
    base_day = date(2025, 9, 23) + timedelta(days=room_num - 1)
    start = datetime.combine(base_day, time(10, 0, 0))
    end = datetime.combine(base_day, time(16, 0, 0))
    total_sec = int((end - start).total_seconds())
    n = len(msgs)
    if n <= 1:
        if n == 1:
            msgs[0]["speak_time"] = start.strftime("%Y-%m-%d %H:%M:%S")
        return
    offsets = sorted(rng.sample(range(total_sec), n))
    for m, off in zip(msgs, offsets):
        m["speak_time"] = (start + timedelta(seconds=off)).strftime("%Y-%m-%d %H:%M:%S")


def apply_times(all_rooms: dict[str, list[dict]]) -> None:
    rng = random.Random(42)
    for room_id, msgs in all_rooms.items():
        room_num = int(room_id.replace("room", ""))
        needs_simulate = room_num <= 15
        if needs_simulate:
            simulate_times_for_room(room_id, msgs, rng)
            continue
        # a16~a21：有 Excel 时间则用；缺失则同房间模拟
        missing = [m for m in msgs if not m["has_excel_time"] or not m["speak_time"]]
        if missing:
            sub_rng = random.Random(42 + room_num)
            simulate_times_for_room(room_id, missing, sub_rng)
        # 保证同房间内时间单调（按当前顺序微调）
        prev = None
        for m in msgs:
            st = datetime.strptime(m["speak_time"], "%Y-%m-%d %H:%M:%S")
            if prev and st <= prev:
                st = prev + timedelta(seconds=rng.randint(30, 120))
                m["speak_time"] = st.strftime("%Y-%m-%d %H:%M:%S")
            prev = datetime.strptime(m["speak_time"], "%Y-%m-%d %H:%M:%S")


def extract_room_title(msgs: list[dict]) -> str:
    if not msgs:
        return "债券销售群"
    first = msgs[0]["raw_content"]
    for pat in [
        r"([\u4e00-\u9fa5]{2,12}(?:公募|私募|公司债))",
        r"((?:24|25)[\u4e00-\u9fa5A-Za-z0-9]{2,12})",
    ]:
        m = re.search(pat, first)
        if m:
            return f"{m.group(1)}销售群"
    return "债券竞争性销售群"


def sql_escape(s: str) -> str:
    return s.replace("\\", "\\\\").replace("'", "''")


def sql_string(s: str) -> str:
    return "'" + sql_escape(s) + "'"


def sort_rooms(rooms: dict[str, list[dict]]) -> OrderedDict:
    return OrderedDict(sorted(rooms.items(), key=lambda x: int(x[0].replace("room", ""))))


def main(argv: list[str] | None = None):
    parser = argparse.ArgumentParser(description="从脱敏 Excel 生成 SQL INSERT 片段")
    parser.add_argument(
        "--xlsx",
        type=Path,
        required=True,
        help="已脱敏的语料 Excel 路径（勿提交真实语料）",
    )
    parser.add_argument(
        "--out",
        type=Path,
        default=OUT_SQL_FRAGMENT,
        help="输出 SQL 片段路径（默认 sql/_generated_seed.sql）",
    )
    args = parser.parse_args(argv)
    xlsx: Path = args.xlsx.resolve()
    if not xlsx.is_file():
        logger.info("error: xlsx not found: %s", xlsx)
        raise SystemExit(2)

    all_rooms = sort_rooms(parse_excel_rows(xlsx))
    apply_times(all_rooms)
    excel_to_wxid, excel_to_name = assign_fictional_identities(all_rooms)

    # members: 簿记 + 虚构映射
    wxid_to_name: dict[str, str] = {BOOKRUNNER_WXID: BOOKRUNNER_NAME}
    for key, wxid in excel_to_wxid.items():
        wxid_to_name[wxid] = excel_to_name[key]

    sorted_wxids = sorted(wxid_to_name.keys(), key=lambda w: int(w.replace("wx_id", "")))
    wxid_to_member_id = {w: i for i, w in enumerate(sorted_wxids, 1)}

    lines: list[str] = []
    lines.append("-- AUTO-GENERATED from redacted corpus Excel (generate_init_from_refs.py)")
    lines.append("")

    room_rows = []
    for i, (rid, msgs) in enumerate(all_rooms.items(), 1):
        case_num = int(rid.replace("room", ""))
        title = f"[a{case_num}] {extract_room_title(msgs)}"
        st = msgs[0]["speak_time"] if msgs else "2025-09-23 10:00:00"
        room_rows.append(
            f"({i}, {sql_string(rid)}, {sql_string(title)}, NULL, NULL, NULL, "
            f"NULL, NULL, NULL, NULL, NULL, 1, {sql_string(st)}, {sql_string(st)})"
        )
    lines.append(
        "INSERT INTO `bond_room` (`id`, `room_id`, `room_name`, `issue_code`, "
        "`issuer_name`, `credit_rating`, `issue_scale`, `payment_date`, "
        "`bookrunner`, `issue_date`, `issue_id`, `status`, `create_time`, "
        "`update_time`) VALUES"
    )
    lines.append(",\n".join(room_rows) + ";")
    lines.append("")

    mem_rows = [
        f"({i}, {sql_string(wxid)}, {sql_string(wxid_to_name[wxid])}, 1)" for i, wxid in enumerate(sorted_wxids, 1)
    ]
    lines.append("INSERT INTO `bond_member` (`id`, `wxid`, `wx_name`, `status`) VALUES")
    lines.append(",\n".join(mem_rows) + ";")
    lines.append("")

    rm_id = 1
    rm_rows = []
    for rid, msgs in all_rooms.items():
        wxids_in_room: OrderedDict[str, None] = OrderedDict()
        wxids_in_room[BOOKRUNNER_WXID] = None
        for m in msgs[1:]:
            k = m["excel_speaker"]
            if k and k in excel_to_wxid:
                wxids_in_room[excel_to_wxid[k]] = None
        for wxid in wxids_in_room:
            rm_rows.append(f"({rm_id}, {sql_string(rid)}, {wxid_to_member_id[wxid]}, 'member')")
            rm_id += 1
    lines.append("INSERT INTO `bond_room_member` (`id`, `room_id`, `member_id`, `role`) VALUES")
    lines.append(",\n".join(rm_rows) + ";")
    lines.append("")

    chat_id = 1
    ad_chat_ids: list[int] = []
    for rid, msgs in all_rooms.items():
        block_rows = []
        ad_idx = next(
            (i for i, m in enumerate(msgs) if is_ad_content(m["raw_content"])),
            0,
        )
        for corpus_id, m in enumerate(msgs):
            if corpus_id == 0:
                wxid = BOOKRUNNER_WXID
            else:
                k = m["excel_speaker"]
                wxid = excel_to_wxid.get(k, BOOKRUNNER_WXID) if k else BOOKRUNNER_WXID
            if corpus_id == ad_idx and is_ad_content(m["raw_content"]):
                ad_chat_ids.append(chat_id)
            st = m["speak_time"]
            raw = m["raw_content"]
            block_rows.append(
                f"({chat_id}, {sql_string(rid)}, {corpus_id}, {sql_string(wxid)}, "
                f"{sql_string(st)}, {sql_string(raw)}, 0, 1, NULL, {sql_string(st)}, {sql_string(st)})"
            )
            chat_id += 1
        lines.append(f"-- {rid}")
        lines.append(
            "INSERT INTO `bond_chat_log` (`id`, `room_id`, `corpus_id`, "
            "`speaker_wxid`, `speak_time`, `raw_content`, `process_status`, "
            "`corpus_source`, `group_id`, `create_time`, `update_time`) VALUES"
        )
        lines.append(",\n".join(block_rows) + ";")
        lines.append("")

    lines.append("-- 各房间首条发行广告 -> corpus_type=2（簿记 wx_id001 / 客户甲）")
    if ad_chat_ids:
        lines.append(f"UPDATE `bond_chat_log` SET `corpus_type` = 2 WHERE `id` IN ({','.join(map(str, ad_chat_ids))});")

    out_path: Path = args.out.resolve()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(lines), encoding="utf-8")

    logger.info(
        "rooms=%s members=%s chats=%s",
        len(all_rooms),
        len(sorted_wxids),
        chat_id - 1,
    )
    logger.info("ad_markers=%s", len(ad_chat_ids))
    logger.info("per room: %s", {k: len(v) for k, v in all_rooms.items()})
    logger.info("written: %s", out_path)


if __name__ == "__main__":
    main()
