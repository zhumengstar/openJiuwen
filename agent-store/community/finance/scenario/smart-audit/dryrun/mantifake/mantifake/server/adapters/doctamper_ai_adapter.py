"""DocTamper (AI 视角) 适配器
复用 DocTamper 的模型与推理，但作为独立的 AI 生成检测器，按 AI 生成检测规则判定：
用 prob_fake 对照 AI 阈值（0.6/0.4）+ 基类 _verdict（>=0.7 fake）。

与篡改维度的 DocTamper 并存，各自独立参与对应维度的加权融合与判决。
"""
from .doctamper_adapter import DocTamperAdapter
from .base import BaseDetector, DetectionResult


class DocTamperAIAdapter(DocTamperAdapter):
    """DocTamper 的 AI 生成检测视角（独立检测器，复用 DocTamper 权重与推理）。"""

    _dimension = 'ai_generated'

    @property
    def name(self) -> str:
        return "DocTamper (AI)"

    @property
    def paper(self) -> str:
        return "CVPR 2023 — DocTamper (AI生成检测视角)"

    def detect(self, image_path: str) -> DetectionResult:
        r = super().detect(image_path)
        # AI 维度：用 prob_fake 按基类规则判定（>=0.7 fake, <=0.3 real, 否则 uncertain）
        # 不使用篡改维度的区域证据（local_peak/bbox）判定逻辑
        r.verdict = self._verdict(r.prob_fake)
        r.dimension = 'ai_generated'
        r.detector_name = "DocTamper (AI)"
        r.detail = f"DocTamper(AI视角) fake_prob: {r.prob_fake:.2%}"
        # AI 维度不需要篡改专属字段
        r.tampered_bboxes = None
        r.region_evidence = {}
        r.heatmap_url = None
        return r
