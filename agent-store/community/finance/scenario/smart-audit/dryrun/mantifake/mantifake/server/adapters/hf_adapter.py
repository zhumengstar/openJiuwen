import torch
from PIL import Image
from transformers import pipeline

from .base import BaseDetector, DetectionResult


class HuggingFaceAdapter(BaseDetector):
    """
    通用 HuggingFace Image Classification 适配器
    自动下载并加载来自 HuggingFace Hub 的鉴伪模型
    """

    def __init__(self, model_id: str, name: str = None, threshold: float = 0.5):
        self._model_id = model_id
        self._name = name or model_id.split('/')[-1]
        self._threshold = threshold
        self._pipeline = None

    @property
    def name(self) -> str:
        return self._name

    @property
    def paper(self) -> str:
        return f"HuggingFace: {self._model_id}"

    def is_ready(self) -> bool:
        # Transformers pipeline will download weights on first run
        return True

    def _load_model(self):
        if self._pipeline is not None:
            return
            
        device_str = "cpu"
        if torch.cuda.is_available():
            device_str = 0
        elif torch.backends.mps.is_available():
            device_str = "mps"
            
        # load pipeline
        self._pipeline = pipeline("image-classification", model=self._model_id, device=device_str)

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        
        img = Image.open(image_path).convert('RGB')
        results = self._pipeline(img)
        
        # 尝试匹配标签（不同模型的假图标签名不同）
        prob_fake = 0.0
        matched = False
        
        for res in results:
            label = res['label'].lower()
            if any(k in label for k in ['fake', 'ai', 'artificial', 'generated']):
                prob_fake = res['score']
                matched = True
                break
                
        if not matched:
            for res in results:
                label = res['label'].lower()
                if any(k in label for k in ['real', 'human', 'authentic']):
                    prob_fake = 1.0 - res['score']
                    matched = True
                    break
        
        # fallback
        if not matched and len(results) > 0:
            prob_fake = results[0]['score']

        return DetectionResult(
            detector_name=self.name,
            prob_fake=round(prob_fake, 4),
            verdict=self._verdict(prob_fake),
            detail=f"{self._model_id} 置信度: {prob_fake:.2%}"
        )

    def release(self):
        self._pipeline = None
        import gc
        gc.collect()
