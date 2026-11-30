"""从 sql/init_bond_all.sql 生成 testcase/e2e/test-case-NNN/ 目录（input.xlsx + test_*.py）。

两种模式：
  --manifest   按 testcase/e2e/cases_manifest.json 生成（每用例 1 小广告 + 1 报价）
  --rooms      按房间全量导出（旧模式，1 小广告 + N 报价）
"""

from __future__ import annotations

import argparse
import json
import logging
import re
import textwrap
from pathlib import Path

import pandas as pd

logger = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parents[1]
TEST_ROOT = ROOT / "testcase" / "e2e"
SQL_PATH = ROOT / "sql" / "init_bond_all.sql"
MANIFEST_PATH = TEST_ROOT / "cases_manifest.json"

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

TEST_PARSE_TEMPLATE = textwrap.dedent(
    '''\
    # -*- coding: utf-8 -*-
    """Parse regression for {case_id} ({room_id}, 1 ad + 1 quote)."""

    import json
    from pathlib import Path

    import pytest

    CASE_DIR = Path(__file__).parent
    INPUT_XLSX = CASE_DIR / "input.xlsx"
    EXPECTED_JSON = CASE_DIR / "expected.json"


    def test_parse(input_bccp, parse_service, assert_parse_fn):
        if not EXPECTED_JSON.is_file():
            pytest.skip("expected.json not recorded yet")
        expected = json.loads(EXPECTED_JSON.read_text(encoding="utf-8"))
        if expected.get("_note") and expected.get("quote_count") is None and not expected.get("quotes"):
            pytest.skip("expected.json is placeholder; record golden output first")
        bccp = input_bccp(INPUT_XLSX)
        result = parse_service(bccp)
        assert_parse_fn(result, expected, bccp=bccp)
    '''
)

AD_ID_RE = re.compile(
    r"UPDATE\s+`bond_chat_log`\s+SET\s+`corpus_type`\s*=\s*2\s+WHERE\s+`id`\s+IN\s*\(([^)]+)\)",
    re.I,
)
ROOM_INSERT_RE = re.compile(r"\(\d+,\s*'(room\d+)',\s*'((?:[^'\\]|\\.)*)'")
MEMBER_INSERT_RE = re.compile(r"\(\d+,\s*'(wx_id\d+)',\s*'((?:[^'\\]|\\.)*)'")
ROOM_BLOCK_RE = re.compile(r"--\s*(room\d+)\s*\n", re.I)
CHAT_ROW_RE = re.compile(
    r"\((\d+),\s*'(room\d+)',\s*(\d+),\s*'([^']*)',\s*'([^']*)',\s*'",
    re.S,
)


def _read_sql_field(sql: str, start: int) -> tuple[str, int]:
    buf = []
    i = start
    while i < len(sql):
        ch = sql[i]
        if ch == "'":
            if i + 1 < len(sql) and sql[i + 1] == "'":
                buf.append("'")
                i += 2
                continue
            return "".join(buf), i + 1
        buf.append(ch)
        i += 1
    return "".join(buf), i


def _parse_room_block(block: str, room_id: str, ad_ids: set[int], members: dict[str, str]) -> list[dict]:
    rows = []
    for m in CHAT_ROW_RE.finditer(block):
        if m.group(2) != room_id:
            continue
        row_id = int(m.group(1))
        corpus_id = int(m.group(3))
        speaker_id = m.group(4)
        speak_time = m.group(5)
        raw_content, _ = _read_sql_field(block, m.end())
        corpus_label = "小广告" if row_id in ad_ids else "报价"
        rows.append(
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
    rows.sort(key=lambda x: x["_sort"])
    for r in rows:
        del r["_sort"]
    return rows


def _parse_ad_ids(sql: str) -> set[int]:
    m = AD_ID_RE.search(sql)
    if not m:
        return set()
    return {int(x.strip()) for x in m.group(1).split(",") if x.strip().isdigit()}


def _parse_rooms(sql: str) -> dict[str, str]:
    rooms = {}
    idx = sql.find("INSERT INTO `bond_room`")
    if idx < 0:
        return rooms
    chunk = sql[idx: idx + 12000]
    for m in ROOM_INSERT_RE.finditer(chunk):
        rooms[m.group(1)] = m.group(2).replace("\\'", "'")
    return rooms


def _parse_members(sql: str) -> dict[str, str]:
    members = {}
    idx = sql.find("INSERT INTO `bond_member`")
    if idx < 0:
        return members
    end = sql.find("INSERT INTO `bond_room_member`", idx)
    chunk = sql[idx: end if end > 0 else idx + 8000]
    for m in MEMBER_INSERT_RE.finditer(chunk):
        members[m.group(1)] = m.group(2).replace("\\'", "'")
    return members


def _split_room_blocks(sql: str) -> dict[str, str]:
    markers = list(ROOM_BLOCK_RE.finditer(sql))
    blocks: dict[str, str] = {}
    for i, m in enumerate(markers):
        room_id = m.group(1).lower()
        start = m.start()
        end = markers[i + 1].start() if i + 1 < len(markers) else len(sql)
        blocks[room_id] = sql[start:end]
    return blocks


def json_placeholder(room_id: str, message_count: int, meta: dict | None = None) -> str:
    payload = {
        "_note": "Replace with golden output after first successful parse run",
        "room_id": room_id,
        "message_count": message_count,
        "quote_count": None,
        "quotes": [],
        "required_fields": ["institution_name"],
    }
    if meta:
        payload.update({k: v for k, v in meta.items() if k not in payload})
    return json.dumps(payload, ensure_ascii=False, indent=2) + "\n"


def _write_case(case_id: str, room_id: str, rows: list[dict], meta: dict | None = None) -> None:
    case_dir = TEST_ROOT / ("test-case-%s" % case_id)
    case_dir.mkdir(parents=True, exist_ok=True)
    pd.DataFrame(rows, columns=COLUMNS).to_excel(case_dir / "input.xlsx", index=False, engine="openpyxl")
    py_name = "test_case_%s.py" % case_id
    (case_dir / py_name).write_text(
        TEST_PARSE_TEMPLATE.format(case_id="test-case-%s" % case_id, room_id=room_id),
        encoding="utf-8",
    )
    expected = case_dir / "expected.json"
    expected.write_text(json_placeholder(room_id, len(rows), meta=meta), encoding="utf-8")


def generate_from_manifest(sql_path: Path, manifest_path: Path, case_ids: list[str] | None = None) -> int:
    sql = sql_path.read_text(encoding="utf-8")
    ad_ids = _parse_ad_ids(sql)
    members = _parse_members(sql)
    blocks = _split_room_blocks(sql)
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    cases = manifest.get("cases") or []
    if case_ids:
        wanted = {c.zfill(3) if c.isdigit() else c for c in case_ids}
        cases = [c for c in cases if str(c.get("case_id")).zfill(3) in wanted or str(c.get("case_id")) in wanted]

    count = 0
    for spec in cases:
        case_id = str(spec["case_id"]).zfill(3) if str(spec["case_id"]).isdigit() else spec["case_id"]
        room_id = spec["room_id"].strip().lower()
        quote_corpus_id = int(spec["quote_corpus_id"])
        block = blocks.get(room_id, "")
        all_rows = _parse_room_block(block, room_id, ad_ids, members) if block else []
        ad_row = next((r for r in all_rows if r["corpus_type"] == "小广告"), None)
        quote_row = next(
            (r for r in all_rows if r["corpus_type"] == "报价" and r["corpus_id"] == quote_corpus_id), None
        )
        if not ad_row:
            logger.info("%s", "SKIP test-case-%s: %s 无小广告" % (case_id, room_id))
            continue
        if not quote_row:
            logger.info("%s", "SKIP test-case-%s: %s 无 corpus_id=%d 报价" % (case_id, room_id, quote_corpus_id))
            continue
        rows = [ad_row, quote_row]
        meta = {
            "case_title": spec.get("title"),
            "difficulty": spec.get("difficulty"),
            "quote_corpus_id": quote_corpus_id,
            "quote_preview": spec.get("quote_preview"),
        }
        _write_case(case_id, room_id, rows, meta=meta)
        logger.info(
            "%s",
            "OK test-case-%s <- %s corpus_id=%d [%s] %s"
            % (case_id, room_id, quote_corpus_id, spec.get("difficulty"), spec.get("title")),
        )
        count += 1
    return count


def generate_full_rooms(sql_path: Path, room_ids: list[str] | None = None) -> int:
    sql = sql_path.read_text(encoding="utf-8")
    ad_ids = _parse_ad_ids(sql)
    rooms = _parse_rooms(sql)
    members = _parse_members(sql)
    blocks = _split_room_blocks(sql)
    targets = room_ids or sorted(rooms.keys(), key=lambda x: int(x.replace("room", "") or 0))
    count = 0
    for room_id in targets:
        room_id = room_id.strip().lower()
        if room_id not in rooms:
            logger.info("%s", "SKIP %s: not in bond_room" % room_id)
            continue
        block = blocks.get(room_id, "")
        rows = _parse_room_block(block, room_id, ad_ids, members) if block else []
        if not rows:
            logger.info("%s", "SKIP %s: no chat rows" % room_id)
            continue
        suffix = room_id.replace("room", "")
        _write_case(suffix, room_id, rows)
        logger.info("%s", "OK %s -> test-case-%s (%d messages)" % (room_id, suffix, len(rows)))
        count += 1
    return count


def main():
    parser = argparse.ArgumentParser(description="Generate e2e test-case-NNN from init_bond_all.sql")
    parser.add_argument("--sql", type=Path, default=SQL_PATH)
    parser.add_argument("--manifest", action="store_true", help="按 cases_manifest.json 生成 1+1 用例")
    parser.add_argument("--rooms", type=str, default="", help="全量房间模式：room016,room001,...")
    parser.add_argument("--clean", action="store_true", help="生成前删除 test-case-* 目录")
    parser.add_argument("--case-ids", type=str, default="", help="仅生成指定用例编号，如 004,010")
    args = parser.parse_args()
    if not args.sql.is_file():
        raise SystemExit("SQL not found: %s" % args.sql)

    TEST_ROOT.mkdir(parents=True, exist_ok=True)
    if args.clean:
        for d in TEST_ROOT.glob("test-case-*"):
            if d.is_dir():
                for f in d.iterdir():
                    f.unlink()
                d.rmdir()
                logger.info("DEL %s", d.name)

    case_ids = [x.strip() for x in args.case_ids.split(",") if x.strip()] or None
    if args.manifest:
        if not MANIFEST_PATH.is_file():
            raise SystemExit("Manifest not found: %s" % MANIFEST_PATH)
        n = generate_from_manifest(args.sql, MANIFEST_PATH, case_ids=case_ids)
    else:
        room_ids = [x.strip() for x in args.rooms.split(",") if x.strip()] or None
        n = generate_full_rooms(args.sql, room_ids=room_ids)

    logger.info("%s", "Generated %d test case(s) under %s" % (n, TEST_ROOT))


if __name__ == "__main__":
    main()
