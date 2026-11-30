import sys

sys.path.append("./server")

from app import build_ai_verdict, build_final_business_verdict, build_tamper_verdict


def test_build_ai_verdict_low_risk_ignores_error_results():
    results = [
        {
            "detector": "CNNDetection",
            "status": "ok",
            "dimension": "ai_generated",
            "prob_fake": 0.08,
            "verdict": "real",
        },
        {
            "detector": "UniversalFakeDetect",
            "status": "error",
            "dimension": "ai_generated",
            "error": "timeout",
        },
    ]

    verdict = build_ai_verdict(results, 0.08)

    assert verdict["verdict"] == "human_likely"
    assert verdict["risk_level"] == "low"
    assert verdict["is_ai_generated"] is False
    assert verdict["supporting_models"] == []


def test_build_ai_verdict_high_risk_uses_supporting_models():
    results = [
        {
            "detector": "AIDE",
            "status": "ok",
            "dimension": "ai_generated",
            "prob_fake": 0.82,
            "verdict": "fake",
        },
        {
            "detector": "DocTamper",
            "status": "ok",
            "dimension": "tampered",
            "prob_fake": 0.05,
            "verdict": "real",
        },
    ]

    verdict = build_ai_verdict(results, 0.82)

    assert verdict["verdict"] == "ai_suspected"
    assert verdict["risk_level"] == "high"
    assert verdict["is_ai_generated"] is True
    assert verdict["supporting_models"][0]["detector"] == "AIDE"


def test_final_business_verdict_tamper_high_wins_over_ai_low():
    ai_verdict = {
        "verdict": "human_likely",
        "risk_level": "low",
        "is_ai_generated": False,
        "confidence_score": 0.06,
    }
    tamper_verdict = {
        "verdict": "tampered_suspected",
        "risk_level": "high",
        "is_tampered": True,
        "confidence_score": 0.91,
        "top_bboxes": [{"bbox": [10, 10, 80, 40], "score": 0.91}],
    }

    verdict = build_final_business_verdict(ai_verdict, tamper_verdict)

    assert verdict["verdict"] == "tampered_suspected"
    assert verdict["risk_level"] == "high"
    assert verdict["review_required"] is True
    assert "tampering" in verdict["drivers"]


def test_final_business_verdict_ai_high_wins_over_tamper_low():
    ai_verdict = {
        "verdict": "ai_suspected",
        "risk_level": "high",
        "is_ai_generated": True,
        "confidence_score": 0.88,
    }
    tamper_verdict = {
        "verdict": "no_tamper_evidence",
        "risk_level": "low",
        "is_tampered": False,
        "confidence_score": 0.05,
    }

    verdict = build_final_business_verdict(ai_verdict, tamper_verdict)

    assert verdict["verdict"] == "ai_suspected"
    assert verdict["risk_level"] == "high"
    assert verdict["review_required"] is True
    assert "aigc" in verdict["drivers"]


def test_final_business_verdict_low_when_both_tracks_low():
    ai_verdict = {
        "verdict": "human_likely",
        "risk_level": "low",
        "is_ai_generated": False,
        "confidence_score": 0.07,
    }
    tamper_verdict = {
        "verdict": "no_tamper_evidence",
        "risk_level": "low",
        "is_tampered": False,
        "confidence_score": 0.04,
    }

    verdict = build_final_business_verdict(ai_verdict, tamper_verdict)

    assert verdict["verdict"] == "pass"
    assert verdict["risk_level"] == "low"
    assert verdict["review_required"] is False


def test_tamper_weak_global_signal_without_region_stays_review():
    results = [
        {
            "detector": "MVSS-Net (Tampering)",
            "status": "ok",
            "dimension": "tampered",
            "prob_fake": 0.46,
            "verdict": "real",
            "region_evidence": {
                "local_peak_score": 0.12,
                "bbox_count": 0,
                "top_bboxes": [],
            },
        }
    ]

    verdict = build_tamper_verdict(results, 0.46)

    assert verdict["verdict"] == "review_recommended"
    assert verdict["risk_level"] == "medium"
    assert verdict["is_tampered"] is False
