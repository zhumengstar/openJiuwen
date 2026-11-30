import logging
import sys
import os
import torch
from torchvision import transforms
from PIL import Image

from .base import BaseDetector, DetectionResult
logger = logging.getLogger(__name__)



class AIDEAdapter(BaseDetector):
    def __init__(self, weight_path: str = None, name: str = "AIDE"):
        self._name = name
        root_dir = os.path.dirname(os.path.dirname(os.path.dirname(__file__)))
        self._weight_path = weight_path
        if not self._weight_path:
            aide_dir = os.path.join(root_dir, 'models_backup', 'aide')
            # 默认检查 GenImage_train.pth，但也支持任意 .pth
            default_path = os.path.join(aide_dir, 'GenImage_train.pth')
            if os.path.isfile(default_path):
                self._weight_path = default_path
            elif os.path.isdir(aide_dir):
                for f in os.listdir(aide_dir):
                    if f.endswith('.pth') or f.endswith('.pt'):
                        self._weight_path = os.path.join(aide_dir, f)
                        break
            if not self._weight_path:
                self._weight_path = default_path

        self._model = None
        self._dct = None
        self._checkpoint_ref = None
        
        # Determine device
        if torch.cuda.is_available():
            self._device = "cuda"
        else:
            self._device = "cpu"  # 强制 AIDE 使用 CPU，MPS 在处理 DCT / ConvNeXt 时存在返回 NaN 的 bug
            
        self.transform_before_test = transforms.Compose([
            transforms.Resize((512, 512)), # 强制缩放至固定尺寸，防止细长图（如电子长票据）导致总像素暴增
            transforms.ToTensor(),
        ])
        
        self.transform_train = transforms.Compose([
            transforms.Resize([256, 256]),
            transforms.Normalize(mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225])
        ])

    @property
    def name(self) -> str:
        return self._name

    @property
    def paper(self) -> str:
        return "AIDE (ICLR 2025)"

    def is_ready(self) -> bool:
        return os.path.exists(self._weight_path)

    def load_model(self):
        """公开加载入口：手动调试脚本（tests/test_aide*.py）通过它触发权重加载。"""
        self._load_model()

    @property
    def device(self) -> str:
        """推理设备（cuda/cpu），允许调试脚本强制切换。"""
        return self._device

    @device.setter
    def device(self, value: str):
        self._device = value

    def _load_model(self):
        if self._model is not None:
            return
            
        root_dir = os.path.dirname(os.path.dirname(os.path.dirname(__file__)))
        aide_path = os.path.join(root_dir, 'detectors', 'aide')
        sys.path.append(aide_path)
        
        # 解决模块重名冲突
        saved_models = sys.modules.pop('models', None)
        saved_data = sys.modules.pop('data', None)
        
        try:
            from models.AIDE import AIDE
            from data.dct import DCT_base_Rec_Module
            
            # Init model architecture
            self._model = AIDE(resnet_path=None, convnext_path=None)
            self._dct = DCT_base_Rec_Module()

            # Load state dict via memory-mapping + assign=True to avoid OOM:
            # The 3.3GB checkpoint + ~4GB model exceeds the container memory
            # limit if copied normally. mmap=True keeps the checkpoint on disk
            # (paged in on demand), and assign=True swaps the model's params to
            # reference the mmap'd tensors instead of copying into the existing
            # random-init buffers — so peak RSS stays near the model size.
            logger.info(f"[{self.name}] 正在加载权重: {self._weight_path}")
            checkpoint = torch.load(
                self._weight_path, map_location='cpu',
                mmap=True, weights_only=True,
            )
            state_dict = checkpoint.get('model', checkpoint) if isinstance(checkpoint, dict) else checkpoint
            missing, unexpected = self._model.load_state_dict(state_dict, strict=False, assign=True)
            if missing:
                logger.info(f"[{self.name}] load_state_dict missing keys: {len(missing)} (示例: {missing[:3]})")
            if unexpected:
                logger.info(f"[{self.name}] load_state_dict unexpected keys: {len(unexpected)} (示例: {unexpected[:3]})")
            # Keep the mmap'd checkpoint alive — assign=True means the model
            # params now reference its tensors. Do NOT delete it.
            self._checkpoint_ref = checkpoint
            import gc
            gc.collect()

            self._model.to(self._device)
            self._model.eval()
            self._dct.to(self._device)
            self._dct.eval()
            logger.info(f"[{self.name}] 权重加载完成。")
            
        finally:
            if saved_models is not None:
                sys.modules['models'] = saved_models
            if saved_data is not None:
                sys.modules['data'] = saved_data
            if aide_path in sys.path:
                sys.path.remove(aide_path)

    def detect(self, image_path: str) -> DetectionResult:
        if not self.is_ready():
            raise FileNotFoundError(f"权重未找到: {self._weight_path}")

        self._load_model()

        try:
            # Load image
            img = Image.open(image_path).convert('RGB')

            # Transform to tensor
            img_t = self.transform_before_test(img).to(self._device) # [C, H, W]

            with torch.no_grad():
                # Extract DCT components
                x_minmin, x_maxmax, x_minmin1, x_maxmax1 = self._dct(img_t)

                # Transform each component to 256x256 and normalize
                x_0 = self.transform_train(img_t)
                x_minmin = self.transform_train(x_minmin.squeeze(0))
                x_maxmax = self.transform_train(x_maxmax.squeeze(0))
                x_minmin1 = self.transform_train(x_minmin1.squeeze(0))
                x_maxmax1 = self.transform_train(x_maxmax1.squeeze(0))

                # Stack to [5, C, H, W]
                inputs = torch.stack([x_minmin, x_maxmax, x_minmin1, x_maxmax1, x_0], dim=0)
                inputs = inputs.unsqueeze(0) # [1, 5, 3, 256, 256]

                # Model inference
                outputs = self._model(inputs)

                # Binary classification logic (0: real, 1: fake)
                prob_fake = torch.softmax(outputs, dim=1)[0, 1].item()

            return DetectionResult(
                detector_name=self.name,
                prob_fake=round(prob_fake, 4),
                verdict=self._verdict(prob_fake),
                detail=f"置信度: {prob_fake:.2%}"
            )

        except Exception as e:
            raise e

    def detect_crops(self, image_path: str, crop_paths: list) -> dict:
        """方案5 串行模式：对每个字段裁剪图单独跑一次 AIDE，返回 mean/max/field_details。
        image_path 仅用于日志，实际推理对每个 crop_path 进行。
        """
        if not crop_paths:
            return {"mean": 0.0, "max": 0.0, "field_details": []}
        if not self.is_ready():
            raise FileNotFoundError(f"权重未找到: {self._weight_path}")
        self._load_model()

        probs = []
        field_details = []
        for i, cp in enumerate(crop_paths):
            if not os.path.isfile(cp):
                continue
            try:
                img = Image.open(cp).convert('RGB')
                img_t = self.transform_before_test(img).to(self._device)
                with torch.no_grad():
                    x_minmin, x_maxmax, x_minmin1, x_maxmax1 = self._dct(img_t)
                    x_0 = self.transform_train(img_t)
                    x_minmin = self.transform_train(x_minmin.squeeze(0))
                    x_maxmax = self.transform_train(x_maxmax.squeeze(0))
                    x_minmin1 = self.transform_train(x_minmin1.squeeze(0))
                    x_maxmax1 = self.transform_train(x_maxmax1.squeeze(0))
                    inputs = torch.stack([x_minmin, x_maxmax, x_minmin1, x_maxmax1, x_0], dim=0)
                    inputs = inputs.unsqueeze(0)
                    outputs = self._model(inputs)
                    prob = torch.softmax(outputs, dim=1)[0, 1].item()
                probs.append(prob)
                field_details.append({"crop_idx": i, "prob": round(prob, 4)})
            except Exception as e:
                # 单个 crop 失败不影响其他
                continue

        if not probs:
            return {"mean": 0.0, "max": 0.0, "field_details": []}
        return {
            "mean": round(sum(probs) / len(probs), 4),
            "max": round(max(probs), 4),
            "field_details": field_details,
        }

    def release(self):
        """AIDE 模型 + DCT 模块 + mmap checkpoint 全部释放。

        convnext_xxlarge 架构 ~4GB，是所有检测器里最重的，必须在下个
        检测器加载前释放，否则多模型叠加会 OOM。
        """
        self._model = None
        self._dct = None
        self._checkpoint_ref = None
        import gc
        gc.collect()
