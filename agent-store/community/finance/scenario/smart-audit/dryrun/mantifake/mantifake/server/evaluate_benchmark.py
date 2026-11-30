import json
import os

from app import build_tamper_verdict, detectors


IMAGE_EXTENSIONS = ('.png', '.jpg', '.jpeg', '.webp')


def _load_cases(dataset_dir):
    dataset_json_path = os.path.join(dataset_dir, 'dataset.json')
    manifest_path = os.path.join(dataset_dir, 'manifest.json')

    if os.path.exists(dataset_json_path):
        with open(dataset_json_path, 'r', encoding='utf-8') as f:
            data = json.load(f)
    elif os.path.exists(manifest_path):
        with open(manifest_path, 'r', encoding='utf-8') as f:
            data = json.load(f)
    else:
        data = []
        for root, dirs, files in os.walk(dataset_dir):
            for file in files:
                if file.lower().endswith(IMAGE_EXTENSIONS):
                    label = 1 if '1_fake' in root else 0
                    data.append({
                        "id": os.path.splitext(file)[0],
                        "path": os.path.join(root, file),
                        "is_ai_generated": bool(label),
                        "is_tampered": bool(label),
                    })

    cases = data.get("cases", data) if isinstance(data, dict) else data
    if not cases:
        raise ValueError("评测集中未找到任何图片数据。")
    return cases


def _resolve_path(dataset_dir, item_path):
    if os.path.isabs(item_path):
        return item_path
    return os.path.normpath(os.path.join(dataset_dir, item_path))


def _bbox_iou(a, b):
    ax1, ay1, ax2, ay2 = a
    bx1, by1, bx2, by2 = b
    ix1, iy1 = max(ax1, bx1), max(ay1, by1)
    ix2, iy2 = min(ax2, bx2), min(ay2, by2)
    iw, ih = max(0, ix2 - ix1), max(0, iy2 - iy1)
    intersection = iw * ih
    if intersection <= 0:
        return 0.0
    area_a = max(0, ax2 - ax1) * max(0, ay2 - ay1)
    area_b = max(0, bx2 - bx1) * max(0, by2 - by1)
    return intersection / max(1, area_a + area_b - intersection)


def _classification_metrics(counts):
    tp, fp, tn, fn = counts["tp"], counts["fp"], counts["tn"], counts["fn"]
    accuracy = (tp + tn) / max(1, tp + fp + tn + fn)
    precision = tp / max(1, tp + fp)
    recall = tp / max(1, tp + fn)
    f1 = 2 * (precision * recall) / max(0.001, precision + recall)
    return {
        "accuracy": round(accuracy * 100, 2),
        "precision": round(precision * 100, 2),
        "recall": round(recall * 100, 2),
        "f1_score": round(f1 * 100, 2),
    }


def _update_counts(counts, expected, predicted):
    if expected and predicted:
        counts["tp"] += 1
    elif not expected and predicted:
        counts["fp"] += 1
    elif not expected and not predicted:
        counts["tn"] += 1
    else:
        counts["fn"] += 1


def _region_hit(expected_regions, predicted_regions, iou_threshold=0.1):
    if not expected_regions:
        return None
    if not predicted_regions:
        return False
    for expected in expected_regions:
        expected_bbox = expected.get("bbox", expected)
        for predicted in predicted_regions:
            predicted_bbox = predicted.get("bbox", predicted)
            if _bbox_iou(expected_bbox, predicted_bbox) >= iou_threshold:
                return True
    return False


def run_evaluation(dataset_dir, scenario_id, routing_strategies):
    """
    运行评估并返回分析报告。
    支持 manifest.json / dataset.json 的结构化 golden cases，并分别评估 AIGC 与篡改维度。
    """
    strategy = next((s for s in routing_strategies.get("scenarios", []) if s["id"] == scenario_id), None)
    if not strategy:
        raise ValueError(f"未找到场景配置: {scenario_id}")

    weights = strategy.get("weights", {})
    cases = _load_cases(dataset_dir)

    ai_counts = {"tp": 0, "fp": 0, "tn": 0, "fn": 0}
    tamper_counts = {"tp": 0, "fp": 0, "tn": 0, "fn": 0}
    region_total = 0
    region_hits = 0
    details = []

    for item in cases:
        img_path = _resolve_path(dataset_dir, item["path"])
        expected_ai = bool(item.get("is_ai_generated", item.get("label", 0)))
        expected_tamper = bool(item.get("is_tampered", item.get("label", 0)))
        expected_regions = item.get("tampered_regions", [])

        detector_results = []
        ai_score = 0.0
        ai_weight = 0.0
        tamper_score = 0.0
        tamper_weight = 0.0

        for name, info in detectors.items():
            weight = weights.get(name, 0.0)
            if not info["ready"] or weight <= 0:
                continue

            try:
                res = info["adapter"].detect(img_path)
                result = {
                    "detector": res.detector_name,
                    "status": "ok",
                    "prob_fake": res.prob_fake,
                    "verdict": res.verdict,
                    "dimension": res.dimension,
                    "tampered_bboxes": res.tampered_bboxes,
                    "region_evidence": res.region_evidence or {},
                    "weight": weight,
                }
                detector_results.append(result)

                if res.prob_fake is None or isinstance(res.prob_fake, str):
                    continue
                if res.dimension == "tampered":
                    tamper_score += res.prob_fake * weight
                    tamper_weight += weight
                else:
                    ai_score += res.prob_fake * weight
                    ai_weight += weight
            except Exception as e:
                detector_results.append({
                    "detector": name,
                    "status": "error",
                    "error": str(e),
                    "dimension": info.get("dimension", "ai_generated"),
                    "weight": weight,
                })

        final_ai_score = ai_score / ai_weight if ai_weight > 0 else 0.0
        final_tamper_score = tamper_score / tamper_weight if tamper_weight > 0 else 0.0
        tamper_verdict = build_tamper_verdict(detector_results, final_tamper_score)

        predicted_ai = final_ai_score >= 0.5
        predicted_tamper = tamper_verdict["verdict"] == "tampered_suspected"
        _update_counts(ai_counts, expected_ai, predicted_ai)
        _update_counts(tamper_counts, expected_tamper, predicted_tamper)

        hit = _region_hit(expected_regions, tamper_verdict.get("top_bboxes", []))
        if hit is not None:
            region_total += 1
            region_hits += 1 if hit else 0

        details.append({
            "id": item.get("id", os.path.basename(img_path)),
            "image": os.path.basename(img_path),
            "expected": {
                "is_ai_generated": expected_ai,
                "is_tampered": expected_tamper,
                "expected_business_verdict": item.get("expected_business_verdict"),
            },
            "predicted": {
                "is_ai_generated": predicted_ai,
                "is_tampered": predicted_tamper,
                "ai_score": round(final_ai_score, 4),
                "tamper_score": round(final_tamper_score, 4),
                "tamper_verdict": tamper_verdict,
            },
            "region_hit": hit,
            "detector_results": detector_results,
        })

    return {
        "scenario": strategy["name"],
        "total_images": len(cases),
        "metrics": {
            "aigc": _classification_metrics(ai_counts),
            "tampering": _classification_metrics(tamper_counts),
            "region_hit_rate": round((region_hits / max(1, region_total)) * 100, 2),
            "region_cases": region_total,
        },
        "counts": {
            "aigc": ai_counts,
            "tampering": tamper_counts,
            "region_hits": region_hits,
        },
        "details": details,
    }
