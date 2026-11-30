"""
无状态语料解析：供 /api/v1/parse 使用，不落库，核心提示词与 LLM 仍在服务端。
"""

import os
import uuid

from .bond_llm_config import bond_normalize_parse_model_id, bond_use_llm
from .bond_llm_pipeline import parse_semantic_to_rows, run_quote_llm
from .quote_parser import parse_quote_message


def _max_quote_messages():
    try:
        from backend.config.settings import BOND_PARSE_SKILLS_SYNC_MAX_QUOTE_MESSAGES

        return int(BOND_PARSE_SKILLS_SYNC_MAX_QUOTE_MESSAGES)
    except ImportError:
        pass
    try:
        from config.settings import BOND_PARSE_SKILLS_SYNC_MAX_QUOTE_MESSAGES

        return int(BOND_PARSE_SKILLS_SYNC_MAX_QUOTE_MESSAGES)
    except ImportError:
        pass
    return int(os.environ.get("BOND_PARSE_SKILLS_SYNC_MAX_QUOTE_MESSAGES", "30"))


def _build_ad_prefix(messages, current_msg):
    parts = []
    cur_t = current_msg["speak_time"]
    for m in messages:
        if m["corpus_type"] != 2:
            continue
        if m["speak_time"] <= cur_t:
            txt = (m.get("raw_content") or "").strip()
            if txt:
                parts.append(txt)
    return "\n\n".join(parts)


def _build_chat_corpus(messages, speaker_id, current_msg):
    lines = []
    corpus_id_to_text = {}
    cur_t = current_msg["speak_time"]
    sid = (speaker_id or "").strip()
    for m in messages:
        if (m.get("speaker_id") or "").strip() != sid:
            continue
        if m["speak_time"] > cur_t:
            continue
        cid = m["corpus_id"]
        txt = m.get("raw_content") or ""
        corpus_id_to_text[cid] = txt
        corpus_id_to_text[str(cid)] = txt
        lines.append(txt)
    return "\n".join(lines), corpus_id_to_text


def build_quote_input_memory(messages, current_msg):
    """内存版 build_quote_llm_input，返回与线上一致的 dict 结构。"""
    ad_prefix = _build_ad_prefix(messages, current_msg)
    chat_corpus_text, corpus_id_to_text = _build_chat_corpus(
        messages,
        current_msg.get("speaker_id"),
        current_msg,
    )
    if ad_prefix and chat_corpus_text:
        text_content = ad_prefix + "\n" + chat_corpus_text
    elif ad_prefix:
        text_content = ad_prefix
    elif chat_corpus_text:
        text_content = chat_corpus_text
    else:
        text_content = ""

    if "竞争性销售" in (chat_corpus_text or ""):
        return {
            "text_content": "",
            "corpus_id_to_text": corpus_id_to_text,
            "skip": True,
            "skip_reason": "内容含竞争性销售，跳过报价解析",
        }

    return {
        "text_content": text_content,
        "corpus_id_to_text": corpus_id_to_text,
        "ad_prefix_len": len(ad_prefix or ""),
        "chat_corpus_len": len(chat_corpus_text or ""),
        "text_content_len": len(text_content or ""),
        "skip": not (text_content or "").strip(),
        "skip_reason": "text_content 为空" if not (text_content or "").strip() else "",
    }


def _default_tranche_from_context(bond_context):
    tranches = (bond_context or {}).get("tranches") or []
    if tranches and isinstance(tranches[0], dict):
        return (tranches[0].get("tranche_name") or "").strip() or None
    return None


def _flatten_quotes_table(items):
    rows = []
    for it in items or []:
        if not it.get("success"):
            continue
        for pr in it.get("parse_results") or []:
            rows.append(
                {
                    "message_id": it.get("message_id"),
                    "corpus_id": it.get("corpus_id"),
                    "speaker_name": it.get("speaker_name"),
                    "institution_name": pr.get("institution_name"),
                    "tranche_name": pr.get("tranche_name"),
                    "bid_rate": pr.get("bid_rate"),
                    "bid_quantity": pr.get("bid_quantity"),
                    "account": pr.get("account"),
                    "volume_raw": pr.get("volume_raw"),
                    "limit_ratio": pr.get("limit_ratio"),
                    "avoid_institution": pr.get("avoid_institution"),
                    "custom_remark": pr.get("custom_remark"),
                    "holding_type": pr.get("holding_type"),
                    "status": pr.get("status"),
                }
            )
    return rows


def _batch_item_row(message, success, results, err=None, note=None):
    row = {
        "message_id": message.get("message_id"),
        "corpus_id": message.get("corpus_id"),
        "speaker_id": message.get("speaker_id"),
        "speaker_name": message.get("speaker_name"),
        "speak_time": message.get("speak_time"),
        "raw_content": (message.get("raw_content") or "")[:500],
        "success": success,
        "error_message": err,
        "parse_results": results or [],
    }
    if note:
        row["parse_note"] = note
    return row


def run_stateless_batch(normalized_bccp, diagnostics=None):
    """
    对归一化后的 BCCP 执行报价解析（仅 corpus_type=1）。
    返回 dict: job_id, status, summary, items, quotes_table, warnings, diagnostics
    """
    messages = normalized_bccp.get("messages") or []
    bond_context = normalized_bccp.get("bond_context") or {}
    parse_options = normalized_bccp.get("parse_options") or {}
    model_id = bond_normalize_parse_model_id(parse_options.get("model_id"))
    use_llm = bond_use_llm()
    default_tranche = _default_tranche_from_context(bond_context)

    quote_msgs = [m for m in messages if m.get("corpus_type") == 1]
    max_sync = _max_quote_messages()
    if len(quote_msgs) > max_sync:
        raise ValueError(
            "报价语料条数 %d 超过同步上限 %d，请分批提交或联系管理员调高 BOND_PARSE_SKILLS_SYNC_MAX_QUOTE_MESSAGES"
            % (len(quote_msgs), max_sync)
        )

    job_id = str(uuid.uuid4())
    items = []
    success_n = 0
    fail_n = 0

    for m in messages:
        if m.get("corpus_type") != 1:
            continue

        wxid = (m.get("speaker_id") or "").strip()
        if wxid.lower() == "wx_id001":
            items.append(_batch_item_row(m, False, [], "簿记账号发言，非报价语料"))
            fail_n += 1
            continue

        inst_name = m.get("institution_name")
        corpus_id = m.get("corpus_id")
        raw = m.get("raw_content") or ""

        if use_llm:
            try:
                built = build_quote_input_memory(messages, m)
                if built.get("skip"):
                    items.append(_batch_item_row(m, False, [], built.get("skip_reason") or "跳过解析"))
                    fail_n += 1
                    continue
                semantic = run_quote_llm(
                    built["text_content"],
                    chat_log_id=m.get("message_id"),
                    diagnostics=diagnostics,
                    model_id=model_id,
                )
                parse_result = parse_semantic_to_rows(
                    semantic,
                    corpus_id,
                    built.get("corpus_id_to_text") or {},
                )
                if not parse_result.ok:
                    items.append(_batch_item_row(m, False, [], parse_result.error or "LLM 结果解析失败"))
                    fail_n += 1
                    continue
                rows = parse_result.rows or []
                if not rows:
                    items.append(_batch_item_row(m, False, [], "无有效申购字段"))
                    fail_n += 1
                    continue
                for r in rows:
                    if not r.get("tranche_name") and default_tranche:
                        r["tranche_name"] = default_tranche
                items.append(_batch_item_row(m, True, rows, None))
                success_n += 1
            except Exception as ex:
                items.append(_batch_item_row(m, False, [], str(ex)[:300]))
                fail_n += 1
        else:
            success, results = parse_quote_message(raw, speaker_wxid=wxid, institution_name=inst_name)
            if success and results:
                for r in results:
                    if not r.get("tranche_name") and default_tranche:
                        r["tranche_name"] = default_tranche
            else:
                results = []
            if success and results:
                items.append(_batch_item_row(m, True, results, None))
                success_n += 1
            else:
                items.append(_batch_item_row(m, False, [], "解析失败"))
                fail_n += 1

    ad_notes = []
    ad_count = sum(1 for m in messages if m.get("corpus_type") == 2)
    if ad_count:
        ad_notes.append("已使用 %d 条小广告语料作为发行上下文（无状态模式不写库）" % ad_count)

    return {
        "schema_version": normalized_bccp.get("schema_version"),
        "client_request_id": normalized_bccp.get("client_request_id"),
        "job_id": job_id,
        "status": "completed",
        "summary": {
            "total_quote_messages": len(quote_msgs),
            "success": success_n,
            "failed": fail_n,
        },
        "items": items,
        "quotes_table": _flatten_quotes_table(items),
        "bond_context": bond_context,
        "notes": ad_notes,
        "parser_mode": "llm" if use_llm else "regex",
    }
