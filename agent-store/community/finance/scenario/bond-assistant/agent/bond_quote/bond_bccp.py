"""
BCCP（Bond Chat Corpus Package）v1.0：外部 Agent 语料包校验与归一化。
"""

from dataclasses import dataclass, field
from datetime import datetime

BCCP_SCHEMA_VERSION = "1.0"

_REQUIRED_MESSAGE_FIELDS = ("corpus_id", "corpus_type", "speak_time", "raw_content")

_CORPUS_TYPE_MAP = {
    "1": 1,
    "2": 2,
    1: 1,
    2: 2,
    "报价": 1,
    "报价语料": 1,
    "小广告": 2,
    "广告": 2,
    "发行": 2,
}


@dataclass
class BccpValidationResult:
    ok: bool
    normalized: dict | None = None
    errors: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)


def _parse_speak_time(val):
    if val is None or val == "":
        return None
    if isinstance(val, datetime):
        return val
    s = str(val).strip().replace("T", " ")
    for fmt in (
        "%Y-%m-%d %H:%M:%S",
        "%Y-%m-%d %H:%M",
        "%Y/%m/%d %H:%M:%S",
        "%Y/%m/%d %H:%M",
    ):
        try:
            return datetime.strptime(s[:19] if len(s) > 16 else s, fmt)
        except ValueError:
            continue
    return None


def _normalize_corpus_type(val):
    if val is None or val == "":
        return None, "corpus_type 不能为空"
    key = val if isinstance(val, int) else str(val).strip()
    if key in _CORPUS_TYPE_MAP:
        return _CORPUS_TYPE_MAP[key], None
    try:
        n = int(key)
        if n in (1, 2):
            return n, None
    except (TypeError, ValueError):
        pass
    return None, "corpus_type 无效（应为 1/报价 或 2/小广告）"


def validate_and_normalize_bccp(payload) -> BccpValidationResult:
    """
    校验 BCCP 请求体并归一化 messages。
    """
    errors = []
    warnings = []
    if not isinstance(payload, dict):
        return BccpValidationResult(False, None, ["请求体须为 JSON 对象"], warnings)

    schema_version = (payload.get("schema_version") or "").strip() or BCCP_SCHEMA_VERSION
    if schema_version != BCCP_SCHEMA_VERSION:
        errors.append("不支持的 schema_version: %s（当前仅支持 %s）" % (schema_version, BCCP_SCHEMA_VERSION))

    messages = payload.get("messages")
    if not isinstance(messages, list) or not messages:
        errors.append("messages 须为非空数组")
        return BccpValidationResult(False, None, errors, warnings)

    bond_context = payload.get("bond_context")
    if bond_context is not None and not isinstance(bond_context, dict):
        errors.append("bond_context 须为对象")
        bond_context = {}

    parse_options = payload.get("parse_options")
    if parse_options is not None and not isinstance(parse_options, dict):
        errors.append("parse_options 须为对象")
        parse_options = {}

    normalized_messages = []
    seen_corpus_ids = set()
    for i, raw in enumerate(messages):
        if not isinstance(raw, dict):
            errors.append("messages[%d] 须为对象" % i)
            continue
        prefix = "messages[%d]" % i
        for f in _REQUIRED_MESSAGE_FIELDS:
            if raw.get(f) is None or (isinstance(raw.get(f), str) and not str(raw.get(f)).strip()):
                if f == "raw_content" and raw.get(f) == "":
                    errors.append("%s.raw_content 不能为空" % prefix)
                elif f != "raw_content":
                    errors.append("%s 缺少 %s" % (prefix, f))

        corpus_id = raw.get("corpus_id")
        try:
            corpus_id = int(corpus_id)
        except (TypeError, ValueError):
            errors.append("%s.corpus_id 须为整数" % prefix)
            continue
        if corpus_id in seen_corpus_ids:
            warnings.append("%s.corpus_id=%s 重复，后出现的条目仍保留" % (prefix, corpus_id))
        seen_corpus_ids.add(corpus_id)

        ctype, ctype_err = _normalize_corpus_type(raw.get("corpus_type"))
        if ctype_err:
            errors.append("%s.%s" % (prefix, ctype_err))
            continue

        st = _parse_speak_time(raw.get("speak_time"))
        if st is None:
            errors.append("%s.speak_time 格式无效" % prefix)
            continue

        content = (raw.get("raw_content") or "").strip()
        if not content:
            errors.append("%s.raw_content 不能为空" % prefix)
            continue

        speaker_id = (raw.get("speaker_id") or raw.get("speaker_wxid") or "").strip()
        if ctype == 1 and not speaker_id:
            errors.append("%s 报价语料须提供 speaker_id（或 speaker_wxid）" % prefix)

        normalized_messages.append(
            {
                "message_id": (raw.get("message_id") or "m-%s" % corpus_id).strip(),
                "corpus_id": corpus_id,
                "corpus_type": ctype,
                "speaker_id": speaker_id,
                "speaker_name": (raw.get("speaker_name") or raw.get("wx_name") or "").strip() or None,
                "institution_name": (raw.get("institution_name") or raw.get("member_institution") or "").strip()
                or None,
                "speak_time": st,
                "raw_content": content,
            }
        )

    if errors:
        return BccpValidationResult(False, None, errors, warnings)

    normalized_messages.sort(
        key=lambda x: (x["speak_time"], x["corpus_id"]),
    )

    only_ids = parse_options.get("only_message_ids") if isinstance(parse_options, dict) else None
    if only_ids:
        id_set = set(str(x) for x in only_ids)
        normalized_messages = [m for m in normalized_messages if m["message_id"] in id_set]

    out = {
        "schema_version": BCCP_SCHEMA_VERSION,
        "client_request_id": (payload.get("client_request_id") or "").strip() or None,
        "bond_context": bond_context or {},
        "messages": normalized_messages,
        "parse_options": parse_options or {},
    }
    return BccpValidationResult(True, out, [], warnings)


def messages_to_csv_rows(messages):
    """导出模板行（表头 + 数据）。"""
    header = [
        "message_id",
        "corpus_id",
        "corpus_type",
        "speaker_id",
        "speaker_name",
        "institution_name",
        "speak_time",
        "raw_content",
    ]
    rows = [header]
    for m in messages or []:
        ct = m.get("corpus_type", 1)
        ct_label = "小广告" if ct == 2 else "报价"
        rows.append(
            [
                m.get("message_id", ""),
                m.get("corpus_id", ""),
                ct_label,
                m.get("speaker_id", ""),
                m.get("speaker_name", "") or "",
                m.get("institution_name", "") or "",
                m.get("speak_time", "").strftime("%Y-%m-%d %H:%M:%S")
                if isinstance(m.get("speak_time"), datetime)
                else (m.get("speak_time") or ""),
                m.get("raw_content", ""),
            ]
        )
    return rows


def bccp_schema_document():
    """返回 API /schema 用的契约说明。"""
    return {
        "schema_version": BCCP_SCHEMA_VERSION,
        "description": "Bond Chat Corpus Package — 债券群聊语料包",
        "required_top_level": ["schema_version", "messages"],
        "message_fields": {
            "message_id": {
                "required": False,
                "type": "string",
                "note": "客户端稳定 ID，响应原样带回",
            },
            "corpus_id": {
                "required": True,
                "type": "integer",
                "note": "群内语料序号，用于历史拼接",
            },
            "corpus_type": {
                "required": True,
                "type": "integer|string",
                "enum": [1, 2, "报价", "小广告"],
            },
            "speaker_id": {"required": "报价语料必填", "type": "string"},
            "speaker_name": {"required": False, "type": "string"},
            "institution_name": {"required": False, "type": "string"},
            "speak_time": {
                "required": True,
                "type": "string",
                "format": "YYYY-MM-DD HH:MM:SS",
            },
            "raw_content": {"required": True, "type": "string"},
        },
        "parse_options": {
            "model_id": "可选，默认使用服务端配置",
            "only_message_ids": "可选，仅解析指定 message_id",
            "parse_advertisement": "可选 bool，是否对小广告单独调 LLM（默认 false，仅作报价上下文）",
            "debug": "可选 bool，返回 diagnostics",
        },
    }
