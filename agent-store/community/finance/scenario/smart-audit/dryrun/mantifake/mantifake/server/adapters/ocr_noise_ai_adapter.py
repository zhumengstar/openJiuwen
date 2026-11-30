"""OCR+Laplacian (AI 视角) 适配器
复用 OCR+Laplacian 的 PaddleOCR + Laplacian + MAD 推理（共享缓存，只跑一次），
但作为独立的 AI 生成检测器，按 AI 生成检测规则判定：
用 prob_fake 对照 AI 阈值（0.6/0.4）+ 基类 _verdict（>=0.7 fake）。

与篡改维度的 OCR+Laplacian 并存，各自独立参与对应维度的加权融合与判决。
"""
from .ocr_noise_adapter import OCRNoiseAdapter
from .base import BaseDetector, DetectionResult


class OCRNoiseAIAdapter(OCRNoiseAdapter):
    """OCR+Laplacian 的 AI 生成检测视角（独立检测器，复用 PaddleOCR 推理）。"""

    _dimension = 'ai_generated'

    @property
    def name(self) -> str:
        return "OCR+Laplacian (AI)"

    @property
    def paper(self) -> str:
        return "SOTA Local Noise Print Analysis (AI生成检测视角)"

    def detect(self, image_path: str) -> DetectionResult:
        # super().detect() 有缓存，PaddleOCR 只跑一次，两个适配器共享结果
        r = super().detect(image_path)
        # AI 维度：用 prob_fake 按基类规则判定（>=0.7 fake, <=0.3 real, 否则 uncertain）
        r.verdict = self._verdict(r.prob_fake)
        r.dimension = 'ai_generated'
        r.detector_name = "OCR+Laplacian (AI)"
        r.detail = f"OCR+Laplacian(AI视角) fake_prob: {r.prob_fake:.2%}"
        # AI 维度不需要篡改专属字段
        r.tampered_bboxes = None
        r.region_evidence = {}
        r.heatmap_url = None
        return r
