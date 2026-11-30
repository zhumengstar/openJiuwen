"""语义抽取：主模型与规则降级统一产出类型化 Assertion。

- 规则路径为确定性降级；模型路径经 ModelExtractorPort（默认未配置→规则降级）。
- 服务端核对覆盖，不信模型自称 complete。
- 原文 offset 用 Unicode 码点、真实位置，重复原句是不同 occurrence。
- 模型候选必须经严格校验：confidence/quote/span/跨客户引用，失败候选丢弃并记录
  abstention，不静默混入规则结果；模型超时/坏 JSON → 规则降级且 status=partial，
  不冒充完整语义成功。
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import datetime
from typing import Protocol

from app.core.errors import UnprocessableEntityError
from app.core.ids import new_id, short_hash
from app.domain.enums import AssertionType, ExtractionQuality, ExtractionStatus
from app.domain.validator import validate_confidence, validate_cross_customer, validate_quote
from app.schemas.dto import AssertionDTO, ExtractionResult
from app.services.llm_extractor import diag_from_exception

RULE_VERSION = "intent-rules-v1"
PROMPT_VERSION = "intent-prompt-v1"

TOPIC_LEXICON: list[tuple[str, tuple[str, ...]]] = [
    ("education_fund", ("教育金", "子女教育", "孩子教育", "学费", "上大学", "教育")),
    ("retirement", ("养老", "退休", "养老金")),
    ("loan", ("贷款", "房贷", "经营贷", "借款", "融资")),
    ("wealth", ("理财", "投资", "基金", "资产配置")),
]

THIRD_PARTY_MARKERS = ("朋友", "同事", "同学", "邻居", "别人", "他人", "我儿子", "我女儿", "我父亲", "我母亲")
UNCERTAIN_MARKERS = ("可能", "也许", "大概", "还没想好", "不确定", "不一定", "再说吧", "犹豫")
CONDITIONAL_MARKERS = ("如果", "要是", "假如", "一旦", "倘若")
PRESENTATION_OBJECTS = ("介绍", "推荐", "产品介绍", "详细", "讲解", "说明会", "推销", "广告", "产品")
POSITIVE_MARKERS = ("需要", "想", "打算", "希望", "准备", "考虑", "计划", "仍需要", "还是需要", "仍然需要", "依旧需要")
WITHDRAW_MARKERS = ("不需要", "不用", "不再需要", "不打算", "取消", "放弃", "不考虑", "不准备")
NEG_PREFIXES = ("不", "没", "别", "无需", "无需再")
# 银行工作人员建议/转述——经理建议不等于
# 客户本人需求；"没有表达/只是建议"类明确否认也不是需求正例。
ASSISTANT_ADVICE_MARKERS = (
    "客户经理建议",
    "理财经理建议",
    "经理建议",
    "银行建议",
    "柜员建议",
    "客户经理推荐",
    "理财经理推荐",
    "经理推荐",
    "顾问建议",
    "客户经理让我",
    "理财经理让我",
    "经理让我",
)
EXPLICIT_DENIAL_MARKERS = (
    "我没有表达",
    "我没表达",
    "没有表达",
    "没有这个需求",
    "没有该需求",
    "我只是听",
    "只是建议",
    "对方的建议",
    "不是我的需求",
    "并非我的需求",
    "不是我要",
    "并未表达",
    "没有打算",
)

_SENTENCE_SPLIT = re.compile(r"[。！？；;\n]+")
_SUB_SPLIT = re.compile(r"[，,]+|(?=(?:但|不过|但是))")


class ModelExtractorPort(Protocol):
    """模型语义候选端口；默认未配置（不假装真实模型）。"""

    def available(self) -> bool:
        ...

    @property
    def model_version(self) -> str:
        ...

    def extract(self, text: str, *, occurred_at: datetime | None) -> list[dict]:
        ...


@dataclass
class Clause:
    text: str
    start: int
    end: int


def segment(text: str, base: int = 0) -> list[Clause]:
    """切句 → 子句，保留真实码点位置（base 为 text 在原文中的起始偏移）。"""
    clauses: list[Clause] = []
    cursor = 0
    for match in _SENTENCE_SPLIT.finditer(text):
        chunk = text[cursor:match.start()]
        if chunk.strip():
            clauses.extend(_split_sub(text, base + cursor, chunk))
        cursor = match.end()
    tail = text[cursor:]
    if tail.strip():
        clauses.extend(_split_sub(text, base + cursor, tail))
    return clauses


def _split_sub(full: str, base: int, chunk: str) -> list[Clause]:
    out: list[Clause] = []
    local = 0
    for m in _SUB_SPLIT.finditer(chunk):
        piece = chunk[local:m.start()]
        if piece.strip():
            out.append(Clause(piece, base + local, base + m.start()))
        # 标点匹配：跳过标点；零宽前瞻（但/不过）：停在本处，保留“但”
        local = m.end() if m.end() > m.start() else m.start()
    piece = chunk[local:]
    if piece.strip():
        out.append(Clause(piece, base + local, base + len(chunk)))
    return out


def segment_sentences(text: str) -> list[Clause]:
    """按句切分（不含子句），用于条件句整体判定。"""
    out: list[Clause] = []
    cursor = 0
    for match in _SENTENCE_SPLIT.finditer(text):
        chunk = text[cursor:match.start()]
        if chunk.strip():
            out.append(Clause(chunk, cursor, match.start()))
        cursor = match.end()
    tail = text[cursor:]
    if tail.strip():
        out.append(Clause(tail, cursor, len(text)))
    return out


def _detect_topics(text: str) -> list[str]:
    found: list[str] = []
    for topic, words in TOPIC_LEXICON:
        for w in words:
            if w in text:
                if topic not in found:
                    found.append(topic)
                break
    return found


def _has_presentation_rejection(text: str) -> bool:
    if any(marker in text for marker in ("不需要", "不用", "别", "无需", "不要")):
        return any(obj in text for obj in PRESENTATION_OBJECTS)
    return False


def _is_withdraw(text: str) -> bool:
    return any(marker in text for marker in WITHDRAW_MARKERS)


def _is_positive(text: str) -> bool:
    # 需在“不需要/不打算”等否定之后再判肯定
    return any(marker in text for marker in POSITIVE_MARKERS)


def classify_clause(clause: str, *, inherited_topic: str | None) -> tuple[str, str | None, str]:
    """返回 (assertion_type, topic, speaker)。

    三类语义区分：
    - 客户经理/理财经理等工作人员的建议 → THIRD_PARTY_REPORT（转述，
      speaker=assistant）——建议不等于客户本人已表达需求；
    - 客户明确否认（"这只是对方的建议，我没有表达养老需求"）→
      不产生 ASSERT_NEED（无其它断言则 NO_RELEVANT_ASSERTION）；
    - 客户本人正向需求表述照旧 ASSERT_NEED（speaker=customer）。
    """
    text = clause
    topics = _detect_topics(text)
    topic = topics[0] if topics else inherited_topic

    # 银行工作人员建议/转述 → THIRD_PARTY_REPORT（先于需求正判）
    if any(m in text for m in ASSISTANT_ADVICE_MARKERS):
        return AssertionType.THIRD_PARTY_REPORT.value, topic, "assistant"

    # 客户明确否认需求（明确未表达）——不出 ASSERT_NEED
    if any(m in text for m in EXPLICIT_DENIAL_MARKERS):
        return AssertionType.NO_RELEVANT_ASSERTION.value, topic, "customer"

    if _has_presentation_rejection(text) and not _is_withdraw(text):
        return AssertionType.REJECT_PRESENTATION.value, topic, "customer"

    if any(m in text for m in THIRD_PARTY_MARKERS) and (_is_withdraw(text) or _is_positive(text)):
        return AssertionType.THIRD_PARTY_REPORT.value, topic, "third_party"

    if any(m in text for m in CONDITIONAL_MARKERS):
        return AssertionType.CONDITIONAL_CHANGE.value, topic, "customer"

    if any(m in text for m in UNCERTAIN_MARKERS) and (_is_withdraw(text) or "变" in text):
        return AssertionType.UNCERTAIN_CHANGE.value, topic, "customer"

    # 撤回 vs 介绍拒绝：介绍拒绝已在上面处理；这里处理真实撤回
    if _is_withdraw(text) and not _has_presentation_rejection(text):
        return AssertionType.WITHDRAW_NEED.value, topic, "customer"

    if _has_presentation_rejection(text):
        return AssertionType.REJECT_PRESENTATION.value, topic, "customer"

    if _is_positive(text) and topic:
        return AssertionType.ASSERT_NEED.value, topic, "customer"

    if topic:
        return AssertionType.NO_RELEVANT_ASSERTION.value, topic, "customer"
    return AssertionType.NO_RELEVANT_ASSERTION.value, None, "customer"


def extract_with_rules(
    text: str, *, occurred_at: datetime | None, context_topic: str | None = None
) -> tuple[list[AssertionDTO], list[dict]]:
    assertions: list[AssertionDTO] = []
    abstentions: list[dict] = []
    inherited_topic: str | None = context_topic
    seq = 0

    for sentence in segment_sentences(text):
        subs = segment(sentence.text, base=sentence.start)
        has_cond = any(any(m in c.text for m in CONDITIONAL_MARKERS) for c in subs) or any(
            m in sentence.text for m in CONDITIONAL_MARKERS
        )
        independent = [c for c in subs if c.text.strip().startswith(("但", "不过", "但是"))]
        if has_cond and not independent:
            topics = _detect_topics(sentence.text)
            topic = topics[0] if topics else inherited_topic
            if topic:
                inherited_topic = topic
            assertions.append(
                _make_assertion(
                    AssertionType.CONDITIONAL_CHANGE.value, topic, "customer", sentence.text, occurred_at, seq
                )
            )
            seq += 1
            continue
        if has_cond and independent:
            # 条件部分整体 CONDITIONAL_CHANGE；独立子句另行判定
            topics = _detect_topics(sentence.text)
            topic = topics[0] if topics else inherited_topic
            if topic:
                inherited_topic = topic
            cond_clause = next((c for c in subs if any(m in c.text for m in CONDITIONAL_MARKERS)), sentence)
            assertions.append(
                _make_assertion(
                    AssertionType.CONDITIONAL_CHANGE.value, topic, "customer", cond_clause.text, occurred_at, seq
                )
            )
            seq += 1
            for c in independent:
                atype, t, speaker = classify_clause(c.text, inherited_topic=inherited_topic)
                if t:
                    inherited_topic = t
                if atype == AssertionType.NO_RELEVANT_ASSERTION.value:
                    continue
                assertions.append(_make_assertion(atype, t, speaker, c.text, occurred_at, seq))
                seq += 1
            continue

        for clause in subs:
            atype, topic, speaker = classify_clause(clause.text, inherited_topic=inherited_topic)
            if topic:
                inherited_topic = topic
            if atype == AssertionType.NO_RELEVANT_ASSERTION.value:
                continue
            assertions.append(_make_assertion(atype, topic, speaker, clause.text, occurred_at, seq))
            seq += 1

    if not assertions:
        abstentions.append({"reason": "no_relevant_assertion", "segment_count": len(segment(text))})
    return assertions, abstentions


def _make_assertion(atype, topic, speaker, raw, occurred_at, seq) -> AssertionDTO:
    polarity = (
        "negative"
        if atype
        in {
            AssertionType.WITHDRAW_NEED.value,
            AssertionType.REJECT_PRESENTATION.value,
        }
        else "unknown"
        if atype == AssertionType.UNCERTAIN_CHANGE.value
        else "positive"
    )
    return AssertionDTO(
        assertion_id=new_id("ast"),
        topic=topic or "",
        speaker=speaker,
        subject_ref="self" if speaker == "customer" else "third_party",
        predicate="need" if atype != AssertionType.REJECT_PRESENTATION.value else "presentation",
        object_ref=topic or "",
        polarity=polarity,
        assertion_type=atype,
        condition_text=raw if atype == AssertionType.CONDITIONAL_CHANGE.value else "",
        condition_resolved=atype != AssertionType.CONDITIONAL_CHANGE.value,
        confidence=None,
        evidence_id="",
        evidence_time=occurred_at,
        sequence_no=seq,
    )


def _model_candidate_to_dto(
    raw: dict, *, customer_id: str, text: str, occurred_at: datetime | None, seq: int
) -> tuple[AssertionDTO | None, str]:
    """模型候选 → 严格校验后的 AssertionDTO。

    校验失败返回 (None, 原因)：丢弃该候选并记 abstention，不静默放行；
    校验通过保留模型给出的 speaker（customer/assistant/third_party），
    助手陈述不会归到客户本人。
    候选可携带 valid_from/valid_to（客户明示适用期限）；
    非法/倒置只拒该字段（视为未给出），不弃整个候选。
    """
    try:
        atype = str(raw.get("assertion_type", ""))
        if atype not in {t.value for t in AssertionType}:
            return None, "invalid_assertion_type"
        speaker = str(raw.get("speaker", "customer"))
        if speaker not in {"customer", "assistant", "third_party"}:
            return None, "invalid_speaker"
        topic = str(raw.get("topic", "")).strip()
        if not topic:
            return None, "missing_topic"
        validate_cross_customer(customer_id, str(raw.get("customer_id", "") or customer_id))
        confidence = validate_confidence(raw.get("confidence"))
        quote = str(raw.get("quote", "") or "")
        # 需求类候选必须有可定位证据片段；空 quote 不是可验证证据，
        # 有 evidence_id 整段引用不等于断言有真实支持片段（D-SEM-EVIDENCE）。
        if not quote:
            return None, "missing_quote"
        validate_quote(quote, text, raw.get("span_start"), raw.get("span_end"))
        polarity = str(raw.get("polarity", ""))
        if polarity not in {"positive", "negative", "unknown"}:
            polarity = "unknown"
        condition_text = str(raw.get("condition_text", "") or "")
        condition_resolved = bool(raw.get("condition_resolved", atype != AssertionType.CONDITIONAL_CHANGE.value))
        ev_time = raw.get("evidence_time")
        if isinstance(ev_time, str):
            from app.core.clock import parse_iso

            ev_time = parse_iso(ev_time)
        c_valid_from, c_valid_to = _parse_claim_window(raw, ev_time)
        return (
            AssertionDTO(
                assertion_id=new_id("ast"),
                topic=topic,
                speaker=speaker,
                subject_ref="self"
                if speaker == "customer"
                else ("assistant" if speaker == "assistant" else "third_party"),
                predicate=str(raw.get("predicate", "need")),
                object_ref=str(raw.get("object_ref", "") or topic),
                polarity=polarity,
                assertion_type=atype,
                condition_text=condition_text,
                condition_resolved=condition_resolved,
                confidence=confidence,
                evidence_id="",
                evidence_time=ev_time if ev_time is not None else occurred_at,
                valid_from=c_valid_from,
                valid_to=c_valid_to,
                sequence_no=seq,
            ),
            "",
        )
    except UnprocessableEntityError as exc:
        return None, f"candidate_rejected:{exc}"
    except Exception as exc:  # 模型候选结构异常：丢该条，不炸主链
        return None, f"candidate_invalid:{type(exc).__name__}"


def _parse_claim_window(raw: dict, ev_time: datetime | None) -> tuple[datetime | None, datetime | None]:
    """解析候选自带的业务适用窗口（可选字段）。

    - 非法值（坏日期/倒置 valid_from>valid_to）：视为未给出（该字段 None），
      不弃整个候选、不伪造期限；
    - 只给 valid_from：valid_to 保持未知（None）；
    - 都未给出：valid_from 缺省=evidence_time（适用从发生时点起），
      valid_to 未知（None）——known_from/known_to 不在候选层解析，
      由落库层用事件 received_at 补缺省（系统获知时点）。
    """
    from app.core.clock import parse_iso

    def _one(key: str) -> datetime | None:
        v = raw.get(key)
        if v is None or (isinstance(v, str) and not v.strip()):
            return None
        if isinstance(v, datetime):
            return v
        if isinstance(v, str):
            try:
                return parse_iso(v)
            except Exception:
                return None
        return None

    valid_from = _one("valid_from")
    valid_to = _one("valid_to")
    if valid_from is not None and valid_to is not None and valid_from > valid_to:
        # 倒置窗口非法：视为未给出，不伪造
        return (None, None)
    if valid_from is None and valid_to is not None:
        # 只给截止：适用起点缺省为发生时点；发生时间未知则保持未知
        valid_from = ev_time
    if valid_from is None and valid_to is None:
        valid_from = ev_time
    return (valid_from, valid_to)


def extract(
    *,
    customer_id: str,
    text: str,
    occurred_at: datetime | None,
    event_id: str | None = None,
    model_port: ModelExtractorPort | None = None,
    truncated: bool = False,
    source_id: str = "",
    context_topic: str | None = None,
) -> ExtractionResult:
    run_id = new_id("ext")
    manifest = [source_id or (event_id or "inline")]
    hashes = [short_hash(text)]
    notes: list[str] = []
    abstentions: list[dict] = []

    model_used = model_port is not None and model_port.available()
    model_version = model_port.model_version if (model_used and model_port is not None) else ""
    raw_assertions: list[dict] = []
    quality = ExtractionQuality.OK.value
    model_failed = False

    if model_used and model_port is not None:
        try:
            raw_assertions = model_port.extract(text, occurred_at=occurred_at)
        except TimeoutError:
            quality = ExtractionQuality.TIMEOUT.value
            raw_assertions = []
            model_failed = True
            notes.append("model_timeout")
            abstentions.append({"reason": "model_timeout", "source": "model"})
        except ValueError as exc:
            quality = ExtractionQuality.BAD_JSON.value
            raw_assertions = []
            model_failed = True
            notes.append(f"bad_json:{exc}")
            # 模型解析失败的
            # 最小诊断证据落 abstentions.detail——parse_subtype（语法/形状/类型）
            # + finish_reason/response_id/output_chars（脱敏响应元数据）。
            # 旧形态异常无诊断属性时字段为 None，不抛错。
            diag = diag_from_exception(exc)
            abstentions.append({"reason": "bad_json", "source": "model", "detail": diag.to_detail()})
        except Exception as exc:  # 模型端点其他故障（认证/限流/断连）：降级规则，不炸重算主链
            quality = ExtractionQuality.TIMEOUT.value
            raw_assertions = []
            model_failed = True
            notes.append(f"model_error:{type(exc).__name__}")
            abstentions.append({"reason": f"model_error:{type(exc).__name__}", "source": "model"})

    assertions: list[AssertionDTO] = []
    model_degraded_to_rules = model_used and model_failed

    if model_used and not model_failed:
        # 模型候选主链：候选 → 严格校验 → 去重合并为最终列表
        rejected: list[str] = []
        seq = 0
        for raw in raw_assertions:
            if not isinstance(raw, dict):
                rejected.append("candidate_not_object")
                continue
            dto, reason = _model_candidate_to_dto(
                raw, customer_id=customer_id, text=text, occurred_at=occurred_at, seq=seq
            )
            if dto is None:
                rejected.append(reason)
                continue
            assertions.append(dto)
            seq += 1
        for reason in rejected:
            abstentions.append({"reason": reason, "source": "model_candidate"})
        if rejected:
            # 部分候选校验失败：隔离坏候选但诚实表达覆盖不完整，
            # 整批不得记 complete（D-SEM-PARTIAL）。
            quality = ExtractionQuality.PARTIAL_COVERAGE.value
            notes.append(f"model_candidates_rejected:{len(rejected)}")
        # 模型无有效产出（拒答/空候选）→ 明确降级到规则（受限范围），不冒充模型语义
        if not assertions:
            model_degraded_to_rules = True
            abstentions.append({"reason": "model_abstained_fallback_rules"})

    if not model_used or model_degraded_to_rules:
        # 规则为明确支持范围的降级：仅在未配置模型或模型降级时执行
        rule_assertions, rule_abstentions = extract_with_rules(
            text, occurred_at=occurred_at, context_topic=context_topic
        )
        if model_degraded_to_rules:
            # 已有模型校验失败的 abstention 记录；规则候选为降级覆盖
            abstentions.append({"reason": "rule_fallback_coverage", "assertions": len(rule_assertions)})
        else:
            abstentions.extend(rule_abstentions)
        assertions.extend(rule_assertions)

    status = ExtractionStatus.COMPLETE.value
    if model_degraded_to_rules and not truncated:
        # 模型超时/坏JSON/空产出降级规则：受限覆盖 → partial，不冒充完整语义成功
        status = ExtractionStatus.PARTIAL.value
    if truncated:
        status = ExtractionStatus.PARTIAL.value
        quality = ExtractionQuality.TRUNCATED.value
        notes.append("input_truncated")
    if quality == ExtractionQuality.PARTIAL_COVERAGE.value and not truncated:
        # 部分候选校验失败被隔离：整批不得记 complete（D-SEM-PARTIAL）
        status = ExtractionStatus.PARTIAL.value
    if not assertions and not truncated:
        # 合法空结果 vs 失败区分
        if quality == ExtractionQuality.OK.value:
            quality = ExtractionQuality.EMPTY_VALID.value

    coverage = {
        "segments": len(segment(text)),
        "assertions": len(assertions),
        "model_used": model_used,
        "model_degraded_to_rules": model_degraded_to_rules,
        "complete_claimed_by_model": False,
    }
    if model_degraded_to_rules and quality == ExtractionQuality.BAD_JSON.value:
        # 解析失败诊断的轻量读侧出口（与 abstentions.detail 同字段）。
        diag_entries = [a for a in abstentions if a.get("reason") == "bad_json" and "detail" in a]
        if diag_entries:
            coverage["model_diag"] = diag_entries[0]["detail"]
    return ExtractionResult(
        run_id=run_id,
        customer_id=customer_id,
        event_id=event_id,
        status=status,
        quality=quality,
        coverage=coverage,
        input_manifest=manifest,
        source_hashes=hashes,
        assertions=assertions,
        unprocessed_sources=[] if not truncated else manifest,
        truncated_sources=manifest if truncated else [],
        abstentions=abstentions,
        model_version=model_version,
        rule_version=RULE_VERSION,
        prompt_version=PROMPT_VERSION if model_used else "",
    )
