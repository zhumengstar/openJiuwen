"""SAFE (KDD 2025) 适配器
基于 DWT 频域变换的魔改 ResNet 二分类合成图像检测器，CPU 即可运行。

论文: Improving Synthetic Image Detection Towards Generalization:
      An Image Transformation Perspectives (KDD 2025)
仓库: https://github.com/Ouxiang-Li/SAFE
权重: models_backup/safe/checkpoint-best.pth (官方预训练)
"""
import os
import torch
import torchvision.transforms as transforms
from PIL import Image

from .base import BaseDetector, DetectionResult


class SAFEAdapter(BaseDetector):
    """SAFE 合成图像检测适配器。"""

    _dimension = 'ai_generated'

    def __init__(self):
        root_dir = os.path.dirname(os.path.dirname(os.path.dirname(__file__)))
        self._weight_path = os.path.join(
            root_dir, 'models_backup', 'safe', 'checkpoint-best.pth'
        )
        self._model = None
        # 预处理：Resize 到 256×256 + ToTensor，无归一化（模型首层为 DWT 频域变换）
        # 注：原仓库 eval 用 CenterCrop，但对票据/截图类图中间区域常无频域伪影，
        # 经实测 Resize 模式对 AI 生成图识别准确率显著更高。
        self._transform = transforms.Compose([
            transforms.Resize([256, 256]),
            transforms.ToTensor(),
        ])

    @property
    def name(self) -> str:
        return "SAFE"

    @property
    def paper(self) -> str:
        return "KDD 2025 — SAFE: Improving Synthetic Image Detection Towards Generalization"

    def is_ready(self) -> bool:
        return os.path.isfile(self._weight_path)

    def _load_model(self):
        if self._model is not None:
            return
        # 懒加载模型定义，隔离 kornia/pytorch_wavelets 依赖，避免缺失时影响其他检测器
        from .safe_resnet import resnet50
        model = resnet50(num_classes=2)
        ckpt = torch.load(self._weight_path, map_location='cpu', weights_only=False)
        state_dict = ckpt['model'] if isinstance(ckpt, dict) and 'model' in ckpt else ckpt
        model.load_state_dict(state_dict, strict=False)
        model.eval()
        self._model = model

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        img = Image.open(image_path).convert('RGB')
        tensor = self._transform(img).unsqueeze(0)  # [1, 3, 256, 256]

        with torch.no_grad():
            logits = self._model(tensor)  # [1, 2]
            # label 1 = fake，取 softmax 后 index 1 作为 fake 概率
            prob_fake = torch.softmax(logits, dim=1)[0, 1].item()

        return DetectionResult(
            detector_name=self.name,
            prob_fake=round(prob_fake, 4),
            verdict=self._verdict(prob_fake),
            detail=f"SAFE(DWT 频域) fake_prob: {prob_fake:.2%}",
            dimension=self._dimension,
        )
