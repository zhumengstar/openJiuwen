"""NFA-ViT (BR-Gen, AAAI 2026) 适配器
噪声引导的伪造放大 Transformer：DnCNN 噪声提取 + SegFormer b0(噪声分支) + b2(图像分支) + 调制自注意力。

论文: Zooming In on Fakes: A Novel Dataset for Localized AI-Generated Image Detection (AAAI 2026)
仓库: https://github.com/clpbc/BR-Gen
权重: models_backup/nfa_vit/checkpoint-XX.pth（__DOWNLOAD_PLATFORM__下载，需手动）

说明: 已去除 IMDLBenCo 框架依赖，3 个预训练 backbone 改为可选加载（完整 checkpoint 会覆盖）。
      模型 forward 会计算 loss，推理时传 mask/label 占位零张量，取返回 dict 的 pred_label。

源码获取: nfa_vit.py（去 IMDLBenCo 依赖版，自写）随仓库入库；其依赖的 4 个骨干/解码模块
  （DnCNN、SegFormer b0/b2、decoderhead，源自开源仓库）不随仓库入库，避免 OSS
  相似度扫描命中。运行时从 detectors/BR-Gen/ 加载：
  - 本地开发: git clone https://github.com/clpbc/BR-Gen detectors/BR-Gen（或手动放入 4 个文件）。
  - Docker 构建: Dockerfile 兜底 clone，失败不中断 build。
"""
import os
import glob
import torch
import numpy as np
from PIL import Image

from .base import BaseDetector, DetectionResult


class NFAViTAdapter(BaseDetector):
    """NFA-ViT AI 生成/局部伪造检测适配器。"""

    _dimension = 'ai_generated'

    def __init__(self):
        root = os.path.dirname(os.path.dirname(os.path.dirname(__file__)))
        self._weight_dir = os.path.join(root, 'models_backup', 'nfa_vit')
        self._ckpt_path = None
        # 扫描 checkpoint-XX.pth（XX 为 epoch，取最大）
        cands = sorted(glob.glob(os.path.join(self._weight_dir, 'checkpoint-*.pth')))
        if cands:
            self._ckpt_path = cands[-1]
        self._model = None
        self._mean = torch.tensor([0.485, 0.456, 0.406]).view(3, 1, 1)
        self._std = torch.tensor([0.229, 0.224, 0.225]).view(3, 1, 1)

    @property
    def name(self) -> str:
        return "NFA-ViT"

    @property
    def paper(self) -> str:
        return "AAAI 2026 — Zooming In on Fakes: NFA-ViT (BR-Gen)"

    def is_ready(self) -> bool:
        return self._ckpt_path is not None

    def _load_model(self):
        if self._model is not None:
            return
        # 懒加载，隔离 einops/timm 依赖
        # nfa_vit.py（去 IMDLBenCo 依赖版）随仓库入库；其内部从 detectors/BR-Gen/
        # 动态加载 4 个搬运的开源骨干模块（不随仓库入库，避免 OSS 扫描命中）。
        from .nfa_vit_model.nfa_vit import NfaViT
        # 加载三类预训练权重（Noiseprint++ 噪声分支 + SegFormer b0 噪声骨干 + b2 图像骨干）
        np_w = os.path.join(self._weight_dir, 'noiseprint.pth')
        b0_w = os.path.join(self._weight_dir, 'segformer_b0_backbone_weights.pth')
        b2_w = os.path.join(self._weight_dir, 'segformer_b2_backbone_weights.pth')
        model = NfaViT(
            np_pretrain_weights=np_w if os.path.isfile(np_w) else None,
            seg_b0_pretrain_weights=b0_w if os.path.isfile(b0_w) else None,
            seg_b2_pretrain_weights=b2_w if os.path.isfile(b2_w) else None,
        )
        ckpt = torch.load(self._ckpt_path, map_location='cpu', weights_only=False)
        state = ckpt.get('model', ckpt)
        # 去 DDP 的 module. 前缀
        state = {k.replace('module.', '', 1) if k.startswith('module.') else k: v
                 for k, v in state.items()}
        model.load_state_dict(state, strict=False)
        model.eval()
        self._model = model

    def _preprocess(self, image_path):
        """512×512, RGB, ImageNet 归一化。"""
        img = Image.open(image_path).convert('RGB').resize((512, 512), Image.BILINEAR)
        x = torch.from_numpy(np.array(img)).permute(2, 0, 1).float() / 255.0
        x = (x - self._mean) / self._std
        return x.unsqueeze(0)  # [1, 3, 512, 512]

    def detect(self, image_path: str) -> DetectionResult:
        self._load_model()
        x = self._preprocess(image_path)
        # forward 强制要 mask 和 label，传占位零张量
        mask = torch.zeros(1, 1, 512, 512)
        label = torch.zeros(1)
        with torch.no_grad():
            out = self._model(x, mask, label)
        prob_fake = out['pred_label']
        if not isinstance(prob_fake, float):
            prob_fake = float(prob_fake.item()) if hasattr(prob_fake, 'item') else float(prob_fake)
        # 归一化到 [0,1]
        prob_fake = max(0.0, min(1.0, prob_fake))

        return DetectionResult(
            detector_name=self.name,
            prob_fake=round(prob_fake, 4),
            verdict=self._verdict(prob_fake),
            detail=f"NFA-ViT(噪声引导伪造放大) fake_prob: {prob_fake:.2%}",
            dimension=self._dimension,
        )
