"""
债券报价语料：拼装 text_content → LLM → 解析 JSON 为结构化行。

开源 agent 包不执行数据库写操作；落库由 dryrun 后端完成。
"""

import json
import logging
import os
import re
import time
from dataclasses import dataclass

import requests
import requests.exceptions

from .assets.few_shot_retriever import FewShotRetriever
from .bond_llm_config import (
    bond_examples_path,
    bond_llm_temperature,
    bond_parse_verbose_log,
    bond_quote_llm_config,
    bond_quote_llm_timeout,
    bond_system_prompt_path,
)
from .utils import clean_account_name, clean_tranche_name

try:
    from backend.common import logger_util as _bond_logger_util
except ImportError:
    try:
        from common import logger_util as _bond_logger_util
    except ImportError:
        _bond_logger_util = None


logger = logging.getLogger(__name__)


@dataclass
class PersistLlmParseParams:
    chat_log_id: int
    corpus_id: int
    corpus_id_to_text: dict
    semantic_result: str


@dataclass
class SemanticParseResult:
    ok: bool
    rows: list[dict] | None = None
    error: str | None = None


def _bond_parse_log(msg):
    if not bond_parse_verbose_log():
        return
    if _bond_logger_util:
        try:
            _bond_logger_util.info(msg)
        except Exception as log_exc:
            logger.debug("bond parse log skipped: %s", log_exc)


def _diag_append(diagnostics, entry):
    if diagnostics is not None:
        diagnostics.append(entry)


def _load_system_prompt_text():
    path = bond_system_prompt_path()
    if not os.path.isfile(path):
        raise FileNotFoundError("报价系统提示词不存在: %s" % path)
    encodings = ("utf-8", "utf-8-sig", "gbk")
    last_err = None
    for enc in encodings:
        try:
            with open(path, encoding=enc) as f:
                t = f.read().strip()
            t = t.replace("\r\n", "\n").replace("\r", "\n")
            return t
        except OSError as enc_err:
            last_err = enc_err
            continue
    raise OSError("无法读取系统提示词: %s" % path) from last_err


def build_ad_prefix_from_chat(cursor, room_id, chat_log_id):
    """
    截至当前报价条 speak_time（含同时刻）之前，群内标记为小广告的 raw_content，按时间拼接。
    与业务一致：发行上下文来自聊天语料，而非反向从 bond_room 拼装。
    """
    cursor.execute(
        """
        SELECT cl.raw_content
        FROM bond_chat_log cl
        INNER JOIN bond_chat_log cur ON cur.id = %s
        WHERE cl.room_id = %s AND cl.corpus_type = 2
          AND cl.speak_time <= cur.speak_time
        ORDER BY cl.speak_time ASC, cl.id ASC
        """,
        (chat_log_id, room_id),
    )
    rows = cursor.fetchall() or []
    parts = []
    for r in rows:
        if isinstance(r, dict):
            txt = (r.get("raw_content") or "").strip()
        else:
            txt = (r[0] or "").strip()
        if txt:
            parts.append(txt)
    return "\n\n".join(parts)


def build_chat_corpus(cursor, room_id, speaker_wxid, chat_log_id):
    """同发言人、截至当前条 speak_time 的 raw_content 拼接与 corpus_id 映射。"""
    cursor.execute(
        """
        SELECT corpus_id, raw_content FROM bond_chat_log
        WHERE room_id = %s AND speaker_wxid = %s
          AND speak_time <= (SELECT speak_time FROM bond_chat_log WHERE id = %s LIMIT 1)
        ORDER BY speak_time ASC
        """,
        (room_id, speaker_wxid, chat_log_id),
    )
    rows = cursor.fetchall() or []
    corpus_id_to_text = {}
    lines = []
    for r in rows:
        if isinstance(r, dict):
            cid, txt = r.get("corpus_id"), r.get("raw_content") or ""
        else:
            cid, txt = r[0], r[1] or ""
        corpus_id_to_text[cid] = txt
        corpus_id_to_text[str(cid)] = txt
        lines.append(txt)
    return "\n".join(lines), corpus_id_to_text


def build_quote_llm_input(cursor, room_id, speaker_wxid, chat_log_id, corpus_id):
    """
    返回 dict: text_content, corpus_id_to_text, skip(bool), skip_reason(str)
    """
    ad_prefix = build_ad_prefix_from_chat(cursor, room_id, chat_log_id)
    chat_corpus_text, corpus_id_to_text = build_chat_corpus(cursor, room_id, speaker_wxid, chat_log_id)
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


def _llm_chat(messages, timeout_sec, chat_log_id=None, diagnostics=None, model_id=None):
    cfg = bond_quote_llm_config(model_id)
    if not cfg.get("api_url") or not cfg.get("api_key") or not cfg.get("model_id"):
        raise OSError(
            "LLM 未配置：需要 BOND_QUOTE_API_URL / BOND_QUOTE_API_KEY / BOND_QUOTE_MODEL_ID（见 .env.example）"
        )
    user_chars = len(messages[-1].get("content") or "") if messages else 0
    sys_chars = len(messages[0].get("content") or "") if messages else 0
    t0 = time.perf_counter()
    _bond_parse_log(
        "[bond_quote][parse] quote_llm_http_begin chat_log_id=%s model=%s timeout_sec=%s sys_chars=%s user_chars=%s"
        % (chat_log_id, cfg.get("model_id"), timeout_sec, sys_chars, user_chars)
    )
    headers = {
        "Content-Type": "application/json",
        "Authorization": "Bearer %s" % str(cfg["api_key"]).strip(),
    }
    body = {
        "model": cfg["model_id"],
        "messages": messages,
        "stream": False,
        "temperature": bond_llm_temperature(),
    }
    try:
        body_chars = len(json.dumps(body, ensure_ascii=False))
    except Exception:
        body_chars = -1
    _bond_parse_log(
        "[bond_quote][parse] quote_llm_payload_size chat_log_id=%s body_chars=%s" % (chat_log_id, body_chars)
    )
    _diag_append(
        diagnostics,
        {
            "step": "quote_llm_payload_size",
            "chat_log_id": chat_log_id,
            "body_chars": body_chars,
        },
    )
    try:
        resp = requests.post(cfg["api_url"], headers=headers, json=body, timeout=timeout_sec)
    except requests.exceptions.Timeout as exc:
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        _bond_parse_log(
            "[bond_quote][parse] quote_llm_http_TIMEOUT chat_log_id=%s elapsed_ms=%s timeout_sec=%s err=%s"
            % (chat_log_id, elapsed_ms, timeout_sec, exc)
        )
        _diag_append(
            diagnostics,
            {
                "step": "quote_llm_http",
                "chat_log_id": chat_log_id,
                "ok": False,
                "error": "timeout",
                "elapsed_ms": elapsed_ms,
                "timeout_sec": timeout_sec,
            },
        )
        raise
    except requests.exceptions.RequestException as exc:
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        _bond_parse_log(
            "[bond_quote][parse] quote_llm_http_REQUEST_ERR chat_log_id=%s elapsed_ms=%s err=%s"
            % (chat_log_id, elapsed_ms, str(exc)[:300])
        )
        _diag_append(
            diagnostics,
            {
                "step": "quote_llm_http",
                "chat_log_id": chat_log_id,
                "ok": False,
                "error": "request",
                "elapsed_ms": elapsed_ms,
                "detail": str(exc)[:400],
            },
        )
        raise
    elapsed_ms = int((time.perf_counter() - t0) * 1000)
    if resp.status_code != 200:
        _bond_parse_log(
            "[bond_quote][parse] quote_llm_http_bad_status chat_log_id=%s elapsed_ms=%s http=%s body=%s"
            % (chat_log_id, elapsed_ms, resp.status_code, (resp.text or "")[:500])
        )
        _diag_append(
            diagnostics,
            {
                "step": "quote_llm_http",
                "chat_log_id": chat_log_id,
                "ok": False,
                "elapsed_ms": elapsed_ms,
                "http_status": resp.status_code,
                "body_preview": (resp.text or "")[:400],
            },
        )
        raise RuntimeError("LLM HTTP %s: %s" % (resp.status_code, resp.text[:800]))
    try:
        data = resp.json()
    except ValueError as exc:
        _bond_parse_log(
            "[bond_quote][parse] quote_llm_http_bad_json chat_log_id=%s elapsed_ms=%s err=%s raw=%s"
            % (chat_log_id, elapsed_ms, exc, (resp.text or "")[:400])
        )
        _diag_append(
            diagnostics,
            {
                "step": "quote_llm_http",
                "chat_log_id": chat_log_id,
                "ok": False,
                "elapsed_ms": elapsed_ms,
                "error": "json_decode",
                "detail": str(exc)[:200],
            },
        )
        raise RuntimeError("LLM 响应非 JSON: %s" % (resp.text[:400],)) from exc
    choices = data.get("choices") or []
    if not choices:
        _bond_parse_log(
            "[bond_quote][parse] quote_llm_http_no_choices chat_log_id=%s elapsed_ms=%s" % (chat_log_id, elapsed_ms)
        )
        _diag_append(
            diagnostics,
            {
                "step": "quote_llm_http",
                "chat_log_id": chat_log_id,
                "ok": False,
                "elapsed_ms": elapsed_ms,
                "error": "no_choices",
            },
        )
        raise RuntimeError("LLM 响应无 choices")
    content = (choices[0].get("message") or {}).get("content") or ""
    _bond_parse_log(
        "[bond_quote][parse] quote_llm_http_ok chat_log_id=%s elapsed_ms=%s resp_chars=%s"
        % (chat_log_id, elapsed_ms, len(content))
    )
    _diag_append(
        diagnostics,
        {
            "step": "quote_llm_http",
            "chat_log_id": chat_log_id,
            "ok": True,
            "elapsed_ms": elapsed_ms,
            "resp_chars": len(content),
        },
    )
    return content


def run_quote_llm(text_content, chat_log_id=None, diagnostics=None, model_id=None):
    """
    报价语料单次 LLM 调用。可选 diagnostics 列表由调用方传入，用于 POST debug=true 时返回前端。
    """
    t_all = time.perf_counter()
    tc = text_content or ""
    _bond_parse_log("[bond_quote][parse] run_quote_llm_start chat_log_id=%s text_len=%s" % (chat_log_id, len(tc)))
    _diag_append(
        diagnostics,
        {
            "step": "run_quote_llm_start",
            "chat_log_id": chat_log_id,
            "text_len": len(tc),
        },
    )
    t_prep = time.perf_counter()
    system_prompt = _load_system_prompt_text()
    retriever = FewShotRetriever(bond_examples_path())
    examples = retriever.retrieve(tc, top_k=3)
    formatted = retriever.format_examples(examples)
    prep_ms = int((time.perf_counter() - t_prep) * 1000)
    _bond_parse_log("[bond_quote][parse] run_quote_llm_few_shot chat_log_id=%s elapsed_ms=%s" % (chat_log_id, prep_ms))
    _diag_append(
        diagnostics,
        {
            "step": "quote_llm_few_shot",
            "chat_log_id": chat_log_id,
            "elapsed_ms": prep_ms,
        },
    )
    if "{retrieved_examples}" in system_prompt:
        system_prompt = system_prompt.replace("{retrieved_examples}", formatted)
    messages = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": tc},
    ]
    out = _llm_chat(
        messages,
        bond_quote_llm_timeout(),
        chat_log_id=chat_log_id,
        diagnostics=diagnostics,
        model_id=model_id,
    )
    total_ms = int((time.perf_counter() - t_all) * 1000)
    _bond_parse_log("[bond_quote][parse] run_quote_llm_done chat_log_id=%s total_ms=%s" % (chat_log_id, total_ms))
    _diag_append(
        diagnostics,
        {
            "step": "run_quote_llm_total",
            "chat_log_id": chat_log_id,
            "elapsed_ms": total_ms,
        },
    )
    return out


def _extract_json_obj(semantic_result):
    if not semantic_result or not isinstance(semantic_result, str):
        return None
    s = semantic_result.strip()
    if "```json" in s:
        parts = s.split("```json")
        for part in parts[1:]:
            if "```" in part:
                s = part.split("```")[0].strip()
                break
    elif "```" in s:
        s = s.split("```")[1].split("```")[0].strip()
    s = re.sub(r"[\x00-\x09\x0b\x0c\x0e-\x1f]", "", s)
    try:
        return json.loads(s)
    except json.JSONDecodeError:
        return None


def _current_corpus_text(corpus_id_to_text, corpus_id):
    if corpus_id is None:
        return ""
    v = corpus_id_to_text.get(corpus_id)
    if v:
        return v
    try:
        return corpus_id_to_text.get(int(corpus_id)) or ""
    except (TypeError, ValueError):
        return corpus_id_to_text.get(str(corpus_id)) or ""


def _filter_bids(parsed_result, corpus_id, corpus_id_to_text):
    bids = list(parsed_result.get("bids") or [])
    if not bids:
        return []
    current_text = _current_corpus_text(corpus_id_to_text, corpus_id)
    filtered = []
    for bid in bids:
        if not isinstance(bid, dict):
            continue
        orig = (bid.get("original_text") or "").strip()
        text_matches = False
        if current_text and orig:
            if orig in current_text or current_text in orig:
                text_matches = True
        if text_matches:
            bid = dict(bid)
            bid["original_text"] = current_text
            filtered.append(bid)
    if not filtered and bids:
        for bid in bids:
            if isinstance(bid, dict):
                b = dict(bid)
                b["original_text"] = current_text
                filtered.append(b)
    return filtered


def _dedupe_latest_bids(bids):
    """
    对同一轮解析结果做“按券取最新”归并：
    - key 默认按 institution_name + account + tranche_name；
    - 若关键字段都空，则退化为原始条目唯一保留（不与他人合并）；
    - 同 key 多条时保留列表中最后一条（通常对应最新报价）。
    """
    if not bids:
        return []
    last_idx_by_key = {}
    bid_by_key = {}
    for idx, bid in enumerate(bids):
        if not isinstance(bid, dict):
            continue
        inst = (bid.get("institution_name") or "").strip()
        acct = clean_account_name(bid.get("account") or "")
        tranche = clean_tranche_name(bid.get("tranche_name") or "")
        # 仅当 tranche_name 明确时才做“按券取最新”；
        # 若 tranche 为空（即便机构/账户相同），不做合并，避免把可用候选误吞掉导致“无有效申购字段”。
        if not tranche:
            key = ("__row__", str(idx))
        else:
            key = (inst, acct, tranche)
        last_idx_by_key[key] = idx
        bid_by_key[key] = bid
    ordered_keys = sorted(last_idx_by_key.keys(), key=lambda k: last_idx_by_key.get(k, 0))
    return [bid_by_key.get(k) for k in ordered_keys if k in bid_by_key]


def _bid_has_signal(bid):
    return bool(
        (bid.get("institution_name") or "").strip()
        or (bid.get("tranche_name") or "").strip()
        or bid.get("bid_rate") not in (None, "")
        or bid.get("bid_quantity") not in (None, "")
        or (bid.get("volume_raw") or "").strip()
    )


def _normalize_rate(val):
    if val is None or val == "":
        return None
    if isinstance(val, (int, float)):
        return float(val)
    s = str(val).strip().replace("%", "").strip()
    try:
        return float(s)
    except (ValueError, TypeError):
        return None


def _normalize_qty(val):
    if val is None or val == "":
        return None
    if isinstance(val, (int, float)):
        return float(val)
    try:
        return float(val)
    except (ValueError, TypeError):
        return None


def parse_semantic_to_rows(semantic_result, corpus_id, corpus_id_to_text) -> SemanticParseResult:
    """
    无落库：将 LLM 语义结果转为 parse_rows（与 persist_llm_parse 输出字段一致）。
    """
    parsed = _extract_json_obj(semantic_result)
    if not isinstance(parsed, dict):
        return SemanticParseResult(False, None, "LLM 返回非 JSON 或解析失败")
    if "bids" not in parsed:
        parsed["bids"] = []
    filtered = _filter_bids(parsed, corpus_id, corpus_id_to_text)
    filtered = _dedupe_latest_bids(filtered)
    if not any(_bid_has_signal(b) for b in filtered):
        return SemanticParseResult(True, [], None)
    out_rows = []
    for bid in filtered:
        if not _bid_has_signal(bid):
            continue
        lr = bid.get("limit_ratio")
        if lr is not None and not isinstance(lr, str):
            lr = ",".join(str(x) for x in lr) if isinstance(lr, (list, tuple)) else str(lr)
        row = {
            "institution_name": (bid.get("institution_name") or "").strip() or None,
            "tranche_name": clean_tranche_name(bid.get("tranche_name") or "") or None,
            "bid_rate": _normalize_rate(bid.get("bid_rate")),
            "bid_quantity": _normalize_qty(bid.get("bid_quantity")),
            "volume_raw": (bid.get("volume_raw") or "").strip() or None,
            "limit_ratio": (lr or "").strip() or None,
            "avoid_institution": (bid.get("avoid_institution") or "").strip() or None,
            "custom_remark": (bid.get("custom_remark") or "").strip() or None,
            "holding_type": (bid.get("holding_type") or "").strip() or None,
            "status": (bid.get("status") or "").strip() or None,
            "original_text": ((bid.get("original_text") or "")[:2000]) or None,
            "account": clean_account_name(bid.get("account") or "") or None,
            "llm_bid_id": bid.get("id") if isinstance(bid.get("id"), int) else None,
        }
        if isinstance(row["llm_bid_id"], str) and row["llm_bid_id"].isdigit():
            row["llm_bid_id"] = int(row["llm_bid_id"])
        out_rows.append(row)
    return SemanticParseResult(True, out_rows, None)


def parse_llm_result_only(params: PersistLlmParseParams) -> SemanticParseResult:
    """仅解析 LLM 语义结果为结构化行；开源 agent 包不提供落库。"""
    return parse_semantic_to_rows(params.semantic_result, params.corpus_id, params.corpus_id_to_text)


# 兼容旧名：禁止写库，仅做解析
def persist_llm_parse(params: PersistLlmParseParams) -> SemanticParseResult:
    return parse_llm_result_only(params)
