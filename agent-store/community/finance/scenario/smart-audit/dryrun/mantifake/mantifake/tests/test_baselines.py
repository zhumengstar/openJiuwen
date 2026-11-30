import json
import os
import sys

sys.path.append("./server")

from PIL import Image

import app as app_module
from adapters.base import DetectionResult


class FakeAdapter:
    def __init__(self, name, dimension, prob, verdict, region_evidence=None):
        self.name = name
        self._dimension = dimension
        self.prob = prob
        self.verdict = verdict
        self.region_evidence = region_evidence or {}
        self.paper = "test"

    def detect(self, image_path):
        return DetectionResult(
            detector_name=self.name,
            prob_fake=self.prob,
            verdict=self.verdict,
            detail="test detector",
            dimension=self._dimension,
            region_evidence=self.region_evidence,
        )


def test_capture_baseline_endpoint_writes_summary_and_case_files(tmp_path):
    dataset_dir = tmp_path / "golden_cases"
    image_dir = dataset_dir / "images"
    image_dir.mkdir(parents=True)
    image_path = image_dir / "ticket.png"
    Image.new("RGB", (120, 80), "white").save(image_path)
    (dataset_dir / "manifest.json").write_text(json.dumps({
        "cases": [{
            "id": "ticket_tamper",
            "path": "images/ticket.png",
            "is_ai_generated": False,
            "is_tampered": True,
            "expected_business_verdict": "tampered_suspected",
            "tampered_regions": [{"field": "date", "bbox": [10, 10, 80, 40]}],
        }]
    }), encoding="utf-8")

    app_module.RESULTS_DIR = str(tmp_path / "results")
    app_module.detectors.clear()
    app_module.detectors.update({
        "FakeAI": {
            "adapter": FakeAdapter("FakeAI", "ai_generated", 0.05, "real"),
            "ready": True,
            "dimension": "ai_generated",
        },
        "FakeTamper": {
            "adapter": FakeAdapter("FakeTamper", "tampered", 0.2, "real", {
                "local_peak_score": 0.72,
                "max_prob": 0.72,
                "tampered_area_ratio": 0.02,
                "bbox_count": 1,
                "top_bboxes": [{"bbox": [10, 10, 80, 40], "score": 0.72}],
            }),
            "ready": True,
            "dimension": "tampered",
        },
    })
    app_module.config_manager.routing_strategies = {
        "scenarios": [{
            "id": "test",
            "name": "Test Scenario",
            "weights": {"FakeAI": 1.0, "FakeTamper": 1.0},
        }]
    }

    client = app_module.app.test_client()
    response = client.post("/api/baselines", json={
        "dataset_dir": str(dataset_dir),
        "scenario_id": "test",
        "name": "unit_baseline",
    })

    assert response.status_code == 200
    payload = response.get_json()
    baseline = payload["baseline"]
    assert baseline["total_cases"] == 1
    assert os.path.exists(baseline["summary_file"])

    case_file = os.path.join(baseline["output_dir"], "ticket_tamper.json")
    assert os.path.exists(case_file)
    case_data = json.loads(open(case_file, encoding="utf-8").read())
    assert case_data["tamper_verdict"]["verdict"] == "tampered_suspected"
    assert case_data["final_business_verdict"]["risk_level"] == "high"
