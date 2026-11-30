"""CNNDetection (CVPR 2020) 适配器
基于 ResNet-50 的二分类检测器，CPU 即可运行。
"""
import os
import sys
import importlib
import torch
import torchvision.transforms as transforms
from PIL import Image

from .base import BaseDetector, DetectionResult

DETECTOR_DIR = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), '..', '..', 'detectors', 'cnn_detection'
))


def _import_resnet():
    """从 CNNDetection 项目精确导入 resnet 模块，避免 sys.path 污染"""
    spec = importlib.util.spec_from_file_location(
        "cnn_detection_resnet",
        os.path.join(DETECTOR_DIR, "networks", "resnet.py")
    )
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class CNNDetectionAdapter(BaseDetector):
    """CNNDetection 适配器"""

    def __init__(self, weight_path: str = None):
        root_dir = os.path.dirname(os.path.dirname(os.path.dirname(__file__)))
        self._weight_path = weight_path
        if not self._weight_path:
            cnn_dir = os.path.join(root_dir, 'models_backup', 'cnn_detection')
            default_path = os.path.join(cnn_dir, 'blur_jpg_prob0.5.pth')
            if os.path.isfile(default_path):
                self._weight_path = default_path
            elif os.path.isdir(cnn_dir):
                for f in os.listdir(cnn_dir):
                    if f.endswith('.pth') or f.endswith('.pt'):
                        self._weight_path = os.path.join(cnn_dir, f)
                        break
            if not self._weight_path:
                self._weight_path = default_path

        self._model = None
        self._transform = transforms.Compose([
            transforms.ToTensor(),
            transforms.Normalize(
                mean=[0.485, 0.456, 0.406],
                std=[0.229, 0.224, 0.225]
            ),
        ])

    @property
    def name(self) -> str:
        return "CNNDetection"

    @property
    def paper(self) -> str:
        return "CVPR 2020 — CNN-generated images are surprisingly easy to spot...for now"

    def is_ready(self) -> bool:
        return os.path.isfile(self._weight_path)

    def _load_model(self):
        if self._model is not None:
            return
        resnet_mod = _import_resnet()
        model = resnet_mod.resnet50(num_classes=1)
        state_dict = torch.load(self._weight_path, map_location='cpu', weights_only=False)
        model.load_state_dict(state_dict['model'])
        model.eval()
        self._model = model

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        img = Image.open(image_path).convert('RGB')
        tensor = self._transform(img).unsqueeze(0)  # [1, 3, H, W]

        with torch.no_grad():
            prob = self._model(tensor).sigmoid().item()

        return DetectionResult(
            detector_name=self.name,
            prob_fake=round(prob, 4),
            verdict=self._verdict(prob),
            detail=f"ResNet-50 二分类置信度: {prob:.2%}"
        )
