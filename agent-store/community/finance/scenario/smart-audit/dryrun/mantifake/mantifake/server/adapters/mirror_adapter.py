"""MIRROR 适配器
基于 DINOv3-Huge + Memory Bank 的 AI 生成图像检测器（Reference-Comparison 范式）。

论文: MIRROR: Manifold Ideal Reference ReconstructOR for Generalizable AI-Generated Image Detection
仓库: https://github.com/349793927/MIRROR
权重: models_backup/mirror/checkpoint-h-cur.pth (含完整 backbone+LoRA+memory_bank+detector)
      models_backup/mirror/mirror_phase1.pth   (Phase1 memory bank 初始化)

说明: DINOv3-Huge 在 HuggingFace 是 gated repo，本适配器通过手动构造 DINOv3ViTModel
架构 + 从 checkpoint 加载完整 backbone 权重的方式绕过 gated 限制，无需 HF token。
"""
import os
import torch
from PIL import Image
import torchvision.transforms.functional as TF

from .base import BaseDetector, DetectionResult


class MIRRORAdapter(BaseDetector):
    """MIRROR AI 生成图像检测适配器。"""

    _dimension = 'ai_generated'

    def __init__(self):
        root = os.path.dirname(os.path.dirname(os.path.dirname(__file__)))
        self._ckpt_path = os.path.join(root, 'models_backup', 'mirror', 'checkpoint-h-cur.pth')
        self._memory_path = os.path.join(root, 'models_backup', 'mirror', 'mirror_phase1.pth')
        self._model = None

    @property
    def name(self) -> str:
        return "MIRROR"

    @property
    def paper(self) -> str:
        return "MIRROR: Manifold Ideal Reference ReconstructOR for Generalizable AIGI Detection"

    def is_ready(self) -> bool:
        return os.path.isfile(self._ckpt_path)

    def _load_model(self):
        if self._model is not None:
            return
        # 懒加载，隔离 transformers/peft 依赖
        from .mirror_model import build_mirror
        memory_path = self._memory_path if os.path.isfile(self._memory_path) else ''
        # backbone_path 含 'huge' 让 build_mirror 设 feature_dim=1280
        model = build_mirror(memory_path=memory_path, backbone_path='dinov3-huge')
        ckpt = torch.load(self._ckpt_path, map_location='cpu', weights_only=False)
        state = ckpt.get('model', ckpt.get('state_dict', ckpt))
        model.load_state_dict(state, strict=False)
        model.eval()
        self._model = model

    def _preprocess(self, image_path):
        """复刻 inference.py 的 eval 预处理：短边 resize 512 + CenterCrop 224 + ToTensor。
        不做外部归一化（ImageNet mean/std 在模型内部 Norm 层完成）。"""
        img = Image.open(image_path).convert('RGB')
        w, h = img.size
        s = 512 / min(w, h)
        img = img.resize((round(w * s), round(h * s)), Image.BICUBIC)
        left = (img.width - 224) // 2
        top = (img.height - 224) // 2
        img = img.crop((left, top, left + 224, top + 224))
        return TF.to_tensor(img).unsqueeze(0)  # [1, 3, 224, 224], [0,1]

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        x = self._preprocess(image_path)
        with torch.no_grad():
            logits, _, _ = self._model(x)  # [1, 2]
            # label 1 = fake
            prob_fake = torch.softmax(logits, dim=1)[0, 1].item()

        return DetectionResult(
            detector_name=self.name,
            prob_fake=round(prob_fake, 4),
            verdict=self._verdict(prob_fake),
            detail=f"MIRROR(DINOv3-H+MemoryBank) fake_prob: {prob_fake:.2%}",
            dimension=self._dimension,
        )
