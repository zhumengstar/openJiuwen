"""
小广告语料解析：LLM 抽取要素。

开源 agent 包不执行数据库写操作；bond_room / bond_bond_tranche 落库由 dryrun 后端完成。
"""

import json
import logging
import os
import re
import time
from datetime import datetime, timezone

import requests
import requests.exceptions

from .bond_llm_config import (
    bond_ad_llm_timeout,
    bond_advertisement_prompt_path,
    bond_parse_verbose_log,
    bond_quote_llm_config,
)


class BondAdvertisementParser:
    """小广告语料解析器；本包仅做 LLM 解析，不落库。"""
    def __init__(self, model_id=None):
        self.model_config = bond_quote_llm_config(model_id)
        if not self.model_config.get("api_url") or not self.model_config.get("api_key"):
            raise OSError("债券小广告解析需要 LLM 配置（.env 中 BOND_QUOTE_API_URL / BOND_QUOTE_API_KEY）")

    @staticmethod
    def _load_system_prompt():
        path = bond_advertisement_prompt_path()
        if not os.path.isfile(path):
            raise FileNotFoundError("小广告提示词不存在: %s" % path)
        with open(path, encoding="utf-8") as f:
            return f.read()

    @staticmethod
    def _parse_llm_response(content):
        try:
            json_str = content
            if "```json" in content:
                json_str = content.split("```json")[1].split("```")[0].strip()
            elif "```" in content:
                parts = content.split("```")
                if len(parts) >= 2:
                    json_str = parts[1].strip()
            else:
                m = re.search(r"\{[\s\S]*\}", content)
                if m:
                    json_str = m.group(0)
            return json.loads(json_str)
        except (json.JSONDecodeError, IndexError):
            return {}

    def _call_llm(self, ad_content):

        def _log(msg):
            if not bond_parse_verbose_log():
                return
            try:
                from backend.common.logger_util import info as _info

                _info(msg)
            except ImportError:
                try:
                    from common.logger_util import info as _info

                    _info(msg)
                except ImportError as exc:
                    logging.getLogger(__name__).debug("logger_util unavailable: %s", exc)

        system_prompt = self._load_system_prompt()
        headers = {
            "Content-Type": "application/json",
            "Authorization": "Bearer %s" % (self.model_config["api_key"] or "").strip(),
        }
        payload = {
            "model": self.model_config["model_id"],
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": ad_content},
            ],
            "stream": False,
            "temperature": 0.1,
        }
        _to = bond_ad_llm_timeout()
        _t0 = time.perf_counter()
        _log("[bond_quote][parse] ad_llm_http_begin ad_chars=%s timeout_sec=%s" % (len(ad_content or ""), _to))
        try:
            resp = requests.post(
                self.model_config["api_url"],
                headers=headers,
                json=payload,
                timeout=_to,
            )
        except requests.exceptions.Timeout as exc:
            _log(
                "[bond_quote][parse] ad_llm_http_TIMEOUT elapsed_ms=%s timeout_sec=%s err=%s"
                % (int((time.perf_counter() - _t0) * 1000), _to, exc)
            )
            raise
        except requests.exceptions.RequestException as exc:
            _log(
                "[bond_quote][parse] ad_llm_http_REQUEST_ERR elapsed_ms=%s err=%s"
                % (int((time.perf_counter() - _t0) * 1000), str(exc)[:200])
            )
            raise
        _elapsed_ms = int((time.perf_counter() - _t0) * 1000)
        if resp.status_code != 200:
            _log(
                "[bond_quote][parse] ad_llm_http_bad_status elapsed_ms=%s http=%s body=%s"
                % (_elapsed_ms, resp.status_code, (resp.text or "")[:400])
            )
            raise RuntimeError("小广告 LLM HTTP %s: %s" % (resp.status_code, resp.text[:500]))
        data = resp.json()
        choices = data.get("choices") or []
        if not choices:
            _log("[bond_quote][parse] ad_llm_http_no_choices elapsed_ms=%s" % _elapsed_ms)
            raise RuntimeError("小广告 LLM 无 choices")
        content = (choices[0].get("message") or {}).get("content") or ""
        _log("[bond_quote][parse] ad_llm_http_ok elapsed_ms=%s resp_chars=%s" % (_elapsed_ms, len(content)))
        return self._parse_llm_response(content)

    @staticmethod
    def _extract_issue_date_from_brackets(ad_content):
        try:
            m = re.search(r"【(.*?)】", ad_content, re.DOTALL)
            if not m:
                return ""
            date_str = m.group(1)
            dm = re.search(r"(\d{4})/(\d{1,2})/(\d{1,2})", date_str)
            if dm:
                return "%s-%s-%s" % (
                    dm.group(1),
                    dm.group(2).zfill(2),
                    dm.group(3).zfill(2),
                )
            dm2 = re.search(r"(\d{1,2})月(\d{1,2})日", date_str)
            if dm2:
                y = datetime.now(timezone.utc).year
                return "%s-%s-%s" % (y, dm2.group(1).zfill(2), dm2.group(2).zfill(2))
            dm3 = re.search(r"(\d{1,2})月(上旬|中旬|下旬)", date_str)
            if dm3:
                y = datetime.now(timezone.utc).year
                return "%s-%s-%s" % (y, dm3.group(1).zfill(2), dm3.group(2))
        except Exception as err:
            logging.getLogger(__name__).debug("issue date extract failed: %s", err, exc_info=True)
        return ""

    def parse_ad_fields(self, ad_content, room_id=None, speaker_wxid=None):
        """LLM 抽取小广告要素，返回结构化 dict；解析失败返回 None。落库请走 dryrun。"""
        extracted = self._extract_issue_date_from_brackets(ad_content)
        llm_result = self._call_llm(ad_content)
        if not isinstance(llm_result, dict):
            return None
        if not llm_result.get("issuer_name") or not llm_result.get("issue_scale"):
            return None

        issue_code = (llm_result.get("issue_code") or room_id or "").strip() or room_id
        credit_enhancement = (llm_result.get("credit_enhancement") or "无增信").strip()
        issue_date_raw = extracted if extracted else (llm_result.get("issue_date") or "")
        issue_date_val = None
        if issue_date_raw:
            try:
                issue_date_val = datetime.strptime(str(issue_date_raw)[:10], "%Y-%m-%d").date()
            except ValueError:
                issue_date_val = None

        tranche_name_str = (llm_result.get("tranche_name") or "").strip()
        bond_code_str = (llm_result.get("bond_code") or "").strip()
        rate_range_str = (llm_result.get("rate_range") or "").strip()
        term_str = (llm_result.get("term") or "").strip()

        tranches = []
        if tranche_name_str and "/" in tranche_name_str:
            names = [x.strip() for x in tranche_name_str.split("/") if x.strip()]
            codes = bond_code_str.split("/") if bond_code_str else []
            rates = rate_range_str.split("/") if rate_range_str else []
            terms = term_str.split("/") if term_str else []
            for idx, name in enumerate(names):
                tranches.append(
                    {
                        "tranche_name": name,
                        "bond_code": codes[idx].strip() if idx < len(codes) else "",
                        "term": terms[idx].strip() if idx < len(terms) else "",
                        "rate_range": rates[idx].strip() if idx < len(rates) else "",
                        "credit_enhancement": credit_enhancement,
                        "sort_order": idx,
                    }
                )
        elif tranche_name_str:
            tranches.append(
                {
                    "tranche_name": tranche_name_str,
                    "bond_code": bond_code_str,
                    "term": term_str,
                    "rate_range": rate_range_str,
                    "credit_enhancement": credit_enhancement,
                    "sort_order": 0,
                }
            )

        return {
            "issue_code": issue_code,
            "issuer_name": (llm_result.get("issuer_name") or "").strip(),
            "credit_rating": (llm_result.get("credit_rating") or "").strip(),
            "issue_scale": (llm_result.get("issue_scale") or "").strip(),
            "issue_date": issue_date_val,
            "bookrunner": (llm_result.get("bookrunner") or speaker_wxid or "").strip(),
            "credit_enhancement": credit_enhancement,
            "tranches": tranches,
        }

    @staticmethod
    def parse_and_update_zj(cursor, connection, room_id, speaker_wxid, ad_content):
        """兼容旧接口：开源 agent 包禁止写库，始终抛出。请使用 dryrun 后端落库。"""
        raise RuntimeError("开源 agent 包不执行数据库写操作。请通过 dryrun 后端完成小广告落库。")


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
