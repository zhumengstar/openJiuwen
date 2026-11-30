"""检测器基类，定义统一接口"""
import gc
from abc import ABC, abstractmethod
from dataclasses import dataclass, field


@dataclass
class DetectionResult:
    """检测结果"""
    detector_name: str       # 检测器名称
    prob_fake: float         # AI 生成概率 (0.0 ~ 1.0)
    verdict: str             # "real" | "fake" | "uncertain"
    detail: str              # 额外说明
    dimension: str = "ai_generated" # "ai_generated" or "tampered"
    heatmap_url: str = None  # 可选的热力图路径
    tampered_bboxes: list = None # 高危文本/区域的 Bounding Boxes (用于精准定位)
    region_evidence: dict = field(default_factory=dict) # 区域级证据，用于篡改业务判定
    field_mean: float = None  # 字段级裁剪后的 mean 概率（方案5 串行模式用）
    field_max: float = None   # 字段级裁剪后的 max 概率（方案5 串行模式用）
    field_details: list = None  # 字段级详情 [{text, bbox, prob}]


class BaseDetector(ABC):
    """所有检测器的抽象基类"""

    @property
    @abstractmethod
    def name(self) -> str:
        """检测器显示名称"""
        ...

    @property
    @abstractmethod
    def paper(self) -> str:
        """论文出处"""
        ...

    @abstractmethod
    def is_ready(self) -> bool:
        """模型权重是否已就绪"""
        ...

    @abstractmethod
    def detect(self, image_path: str) -> DetectionResult:
        """
        对单张图片进行检测
        :param image_path: 图片文件路径
        :return: DetectionResult
        """
        ...

    def _verdict(self, prob: float, fake_th: float = 0.7, real_th: float = 0.3) -> str:
        if prob >= fake_th:
            return "fake"
        elif prob <= real_th:
            return "real"
        return "uncertain"

    def release(self):
        """释放已加载的模型权重，释放显存/内存。

        检测循环在调用 detect() 之后调用此方法，确保同一时刻只有一个
        重模型驻留内存，避免多检测器叠加导致 OOM。子类如有额外的模型
        引用（DCT、pipeline、checkpoint mmap 等）应重写此方法并清理。
        """
        if getattr(self, '_model', None) is not None:
            self._model = None
        gc.collect()
