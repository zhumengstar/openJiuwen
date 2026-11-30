"""UniversalFakeDetect (CVPR 2023) 适配器
使用 CLIP ViT-L/14 提取特征 + 线性分类头。
"""
import os
import sys
import torch
import torchvision.transforms as transforms
from PIL import Image

from .base import BaseDetector, DetectionResult

DETECTOR_DIR = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), '..', '..', 'detectors', 'universal_fake_detect'
))

# CLIP 归一化参数
CLIP_MEAN = [0.48145466, 0.4578275, 0.40821073]
CLIP_STD = [0.26862954, 0.26130258, 0.27577711]


class UniversalFakeDetectAdapter(BaseDetector):
    """UniversalFakeDetect 适配器"""

    def __init__(self, weight_path: str = None, arch: str = "CLIP:ViT-L/14"):
        root_dir = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
        self._weight_path = weight_path
        if not self._weight_path:
            # 优先检查 models_backup
            path_backup = os.path.join(root_dir, 'models_backup', 'universal_fake_detect', 'fc_weights.pth')
            # 其次检查自带的 submodule
            path_submodule = os.path.join(
                root_dir, 'detectors', 'universal_fake_detect', 'pretrained_weights', 'fc_weights.pth')
            
            if os.path.isfile(path_backup):
                self._weight_path = path_backup
            elif os.path.isfile(path_submodule):
                self._weight_path = path_submodule
            else:
                self._weight_path = path_backup # fallback

        self._arch = arch
        self._model = None
        self._transform = transforms.Compose([
            transforms.CenterCrop(224),
            transforms.ToTensor(),
            transforms.Normalize(mean=CLIP_MEAN, std=CLIP_STD),
        ])

    @property
    def name(self) -> str:
        return "UniversalFakeDetect"

    @property
    def paper(self) -> str:
        return "CVPR 2023 — Towards Universal Fake Image Detectors"

    def is_ready(self) -> bool:
        return os.path.isfile(self._weight_path)

    def _load_model(self):
        if self._model is not None:
            return
        root_dir = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
        local_clip_candidates = [
            os.path.join(root_dir, "models_backup", "universal_fake_detect", "ViT-L-14.pt"),
            os.path.join(root_dir, "clip_cache", "ViT-L-14.pt"),
        ]
        clip_cache_dir = os.path.expanduser("~/.cache/clip")
        os.makedirs(clip_cache_dir, exist_ok=True)
        clip_cache_path = os.path.join(clip_cache_dir, "ViT-L-14.pt")
        for candidate in local_clip_candidates:
            if os.path.isfile(candidate) and not os.path.exists(clip_cache_path):
                try:
                    os.symlink(candidate, clip_cache_path)
                except OSError:
                    import shutil
                    shutil.copy2(candidate, clip_cache_path)
                break

        # 临时添加 DETECTOR_DIR 到 sys.path 用于导入
        added = False
        if DETECTOR_DIR not in sys.path:
            sys.path.append(DETECTOR_DIR)
            added = True
            
        # 解决 sys.modules 冲突问题
        saved_models = sys.modules.pop('models', None)
        
        try:
            from models import get_model
            model = get_model(self._arch)
            state_dict = torch.load(self._weight_path, map_location='cpu', weights_only=False)
            model.fc.load_state_dict(state_dict)
            model.eval()
            self._model = model
        finally:
            if saved_models is not None:
                sys.modules['models'] = saved_models
            if added and DETECTOR_DIR in sys.path:
                sys.path.remove(DETECTOR_DIR)

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        img = Image.open(image_path).convert('RGB')
        tensor = self._transform(img).unsqueeze(0)

        with torch.no_grad():
            prob = self._model(tensor).sigmoid().item()

        return DetectionResult(
            detector_name=self.name,
            prob_fake=round(prob, 4),
            verdict=self._verdict(prob),
            detail=f"CLIP ViT-L/14 特征 + 线性分类器置信度: {prob:.2%}"
        )
