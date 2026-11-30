"""双轨判定纯逻辑模块。

从 ``app.py`` 抽取的 AI 生成 / 局部篡改 / 业务综合结论 / LLM 策略调整四组
纯函数，便于在无需 Flask 与各检测器适配器（torch / cv2 / easyocr 等）的环境下
单独做单元测试。

设计要点：
- ``build_ai_verdict`` / ``build_tamper_verdict`` 接受可选 ``settings``；
  ``settings`` 为空时惰性实例化 ``ConfigManager`` 读取主设置回退，避免与
  ``app.py`` 中的全局 ``config_manager`` 实例产生循环依赖。
- 两条轨（AIGC / Tampering）独立打分，``build_final_business_verdict`` 取较高
  风险等级融合，互不抵消。
- ``apply_llm_verdict_strategy`` 按 strict / lenient / llm_based 三种策略用大模型
  结论调整综合结论；大模型缺失或 unknown 时不改结论。
"""
from __future__ import annotations


def _safe_float(value, default=0.0):
    try:
        if value is None or isinstance(value, str) and value.lower() == "nan":
            return default
        parsed = float(value)
        if parsed != parsed:  # NaN
            return default
        return parsed
    except (TypeError, ValueError):
        return default


def _resolve_settings(settings):
    """settings 为空时惰性读取主设置回退，避免循环导入。"""
    if isinstance(settings, dict):
        return settings
    from config_manager import ConfigManager
    return ConfigManager().settings


def build_ai_verdict(results, ensemble_score, settings=None):
    """Build the AIGC verdict independently from local tamper evidence.

    settings: 可选，传入场景有效配置以使用场景级阈值；不传则回退主设置。
    """
    ai_results = [
        r for r in results
        if r.get("dimension") != "tampered" and r.get("status") == "ok"
    ]
    supporting_models = []
    max_detector_prob = 0.0
    detector_fake = False

    for r in ai_results:
        prob = _safe_float(r.get("prob_fake"))
        max_detector_prob = max(max_detector_prob, prob)
        is_supporting = prob >= 0.6 or r.get("verdict") == "fake"
        detector_fake = detector_fake or r.get("verdict") == "fake"
        if is_supporting:
            supporting_models.append({
                "detector": r.get("detector"),
                "prob_fake": round(prob, 4),
                "verdict": r.get("verdict"),
            })

    supporting_models.sort(key=lambda item: item.get("prob_fake") or 0, reverse=True)
    confidence_score = max(_safe_float(ensemble_score), max_detector_prob)

    _s = _resolve_settings(settings)
    high_th = _s.get("ai_high_threshold", 0.6)
    med_th = _s.get("ai_medium_threshold", 0.4)

    if confidence_score >= high_th or detector_fake:
        verdict = "ai_suspected"
        risk_level = "high"
        is_ai_generated = True
        reason = f"AI 生成检测器分值({confidence_score:.2f})超过高风险阈值({high_th})。"
    elif confidence_score >= med_th:
        verdict = "review_recommended"
        risk_level = "medium"
        is_ai_generated = False
        reason = f"分值({confidence_score:.2f})处于疑似区间({med_th}-{high_th})，建议人工复核。"
    else:
        verdict = "human_likely"
        risk_level = "low"
        is_ai_generated = False
        reason = "AI 生成检测器未发现明显异常。"

    return {
        "verdict": verdict,
        "risk_level": risk_level,
        "is_ai_generated": is_ai_generated,
        "confidence_score": round(confidence_score, 4),
        "ensemble_score": round(_safe_float(ensemble_score), 4),
        "max_detector_prob": round(max_detector_prob, 4),
        "supporting_models": supporting_models[:5],
        "reason": reason,
    }


def build_tamper_verdict(results, ensemble_score, settings=None):
    """Build the business tamper verdict from region evidence before score averages.

    settings: 可选，传入场景有效配置以使用场景级阈值；不传则回退主设置。
    """
    tamper_results = [
        r for r in results
        if r.get("dimension") == "tampered" and r.get("status") == "ok"
    ]
    evidence_items = []
    top_bboxes = []
    max_local_peak = 0.0
    max_detector_prob = 0.0

    for r in tamper_results:
        evidence = r.get("region_evidence") or {}
        local_peak = float(evidence.get("local_peak_score") or r.get("prob_fake") or 0.0)
        detector_prob = float(r.get("prob_fake") or 0.0)
        bbox_count = int(evidence.get("bbox_count") or len(r.get("tampered_bboxes") or []))

        max_local_peak = max(max_local_peak, local_peak)
        max_detector_prob = max(max_detector_prob, detector_prob)

        for item in evidence.get("top_bboxes") or []:
            bbox = item.get("bbox")
            if not bbox:
                continue
            top_bboxes.append({
                "detector": r.get("detector"),
                "bbox": bbox,
                "score": item.get("score", local_peak),
                "area_ratio": item.get("area_ratio"),
            })

        if bbox_count > 0:
            evidence_items.append({
                "detector": r.get("detector"),
                "local_peak_score": round(local_peak, 4),
                "max_prob": round(float(evidence.get("max_prob") or detector_prob), 4),
                "tampered_area_ratio": evidence.get("tampered_area_ratio"),
                "bbox_count": bbox_count,
                "verdict": r.get("verdict"),
            })

    top_bboxes.sort(key=lambda item: item.get("score") or 0, reverse=True)
    _s = _resolve_settings(settings)
    strong_th = _s.get("tamper_strong_threshold", 0.25)
    med_th = _s.get("tamper_medium_threshold", 0.45)

    strong_region_evidence = any(
        item["bbox_count"] > 0 and item["local_peak_score"] >= strong_th for item in evidence_items)
    weak_region_evidence = bool(evidence_items)
    detector_fake = any(r.get("verdict") == "fake" for r in tamper_results)
    # 弱区域证据 / 检测器判假 / 集成分值过线 / 局部峰值过高，任一命中即建议人工复核
    medium_evidence = (weak_region_evidence or detector_fake
                       or ensemble_score >= med_th or max_local_peak >= 0.35)

    if strong_region_evidence:
        verdict = "tampered_suspected"
        risk_level = "high"
        is_tampered = True
        reason = f"检测到局部强响应({strong_th}+)，优先按区域证据判定为篡改嫌疑。"
    elif medium_evidence:
        verdict = "review_recommended"
        risk_level = "medium"
        is_tampered = False
        reason = f"存在可疑篡改信号(分值:{ensemble_score:.2f} / 阈值:{med_th})，建议人工复核。"
    else:
        verdict = "no_tamper_evidence"
        risk_level = "low"
        is_tampered = False
        reason = "未发现稳定局部篡改区域。"

    return {
        "verdict": verdict,
        "risk_level": risk_level,
        "is_tampered": is_tampered,
        "confidence_score": round(max(ensemble_score, max_local_peak, max_detector_prob), 4),
        "ensemble_score": round(ensemble_score, 4),
        "max_local_peak_score": round(max_local_peak, 4),
        "evidence_detectors": evidence_items,
        "top_bboxes": top_bboxes[:5],
        "reason": reason,
    }


def build_final_business_verdict(ai_verdict, tamper_verdict):
    """Fuse independent tracks into one business verdict without cross-track cancellation."""
    risk_rank = {"low": 0, "medium": 1, "high": 2}
    ai_risk = ai_verdict.get("risk_level", "low")
    tamper_risk = tamper_verdict.get("risk_level", "low")
    final_risk = ai_risk if risk_rank.get(ai_risk, 0) >= risk_rank.get(tamper_risk, 0) else tamper_risk

    drivers = []
    if risk_rank.get(ai_risk, 0) > 0 or ai_verdict.get("is_ai_generated"):
        drivers.append("aigc")
    if risk_rank.get(tamper_risk, 0) > 0 or tamper_verdict.get("is_tampered"):
        drivers.append("tampering")

    if final_risk == "high":
        if tamper_risk == "high":
            verdict = "tampered_suspected"
            summary = "发现局部篡改高风险证据，建议进入人工复核。"
        elif ai_risk == "high":
            verdict = "ai_suspected"
            summary = "发现 AI 生成高风险信号，建议进入人工复核。"
        else:
            verdict = "high_risk"
            summary = "发现高风险异常信号，建议进入人工复核。"
        review_required = True
    elif final_risk == "medium":
        verdict = "review_recommended"
        summary = "存在可疑信号但证据不足，建议人工复核。"
        review_required = True
    else:
        verdict = "pass"
        summary = "未发现明显 AI 生成或局部篡改证据。"
        review_required = False

    return {
        "verdict": verdict,
        "risk_level": final_risk,
        "summary": summary,
        "review_required": review_required,
        "drivers": drivers,
        "ai_verdict": ai_verdict.get("verdict"),
        "tamper_verdict": tamper_verdict.get("verdict"),
    }


def apply_llm_verdict_strategy(final_business_verdict, judgement, strategy):
    """根据判定策略，用大模型诊断结论调整综合业务结论的风险等级。

    - strict（从严判定）：只升不降，大模型判 high 则将综合结论提升为 high（与历史逻辑一致）。
    - lenient（从宽判定）：只降不升，大模型判 low 则将综合结论降为 low。
    - llm_based（以大模型结果为准）：综合结论直接取大模型的 risk_level 覆盖。

    大模型结论缺失或为 unknown 时，综合结论保持不变。
    """
    if not judgement:
        return final_business_verdict

    llm_risk = judgement.get('risk_level')
    if llm_risk not in ('low', 'medium', 'high'):
        return final_business_verdict

    cur_risk = final_business_verdict.get('risk_level', 'low')

    def rewrite_to(risk, summary):
        final_business_verdict['risk_level'] = risk
        if risk == 'high':
            final_business_verdict['verdict'] = 'ai_suspected'
            final_business_verdict['review_required'] = True
            if 'aigc' not in final_business_verdict.get('drivers', []):
                final_business_verdict.setdefault('drivers', []).append('aigc')
        elif risk == 'medium':
            final_business_verdict['verdict'] = 'review_recommended'
            final_business_verdict['review_required'] = True
        else:  # low
            final_business_verdict['verdict'] = 'pass'
            final_business_verdict['review_required'] = False
        final_business_verdict['summary'] = summary

    if strategy == 'llm_based':
        if llm_risk != cur_risk:
            rewrite_to(llm_risk, f'大模型诊断结论为 {llm_risk}，已据此设定综合业务结论。')
        return final_business_verdict

    if strategy == 'lenient':
        if llm_risk == 'low' and cur_risk != 'low':
            rewrite_to('low', '大模型诊断未发现明显风险，综合结论已降级。')
        return final_business_verdict

    # 默认 strict（从严判定）：只升不降，大模型判 high 才提升
    if llm_risk == 'high' and cur_risk != 'high':
        rewrite_to('high', '大模型视觉诊断发现 AI 生成高风险信号。')
    return final_business_verdict
