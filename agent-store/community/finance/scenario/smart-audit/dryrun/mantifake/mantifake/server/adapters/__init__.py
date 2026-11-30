from .base import BaseDetector, DetectionResult
from .cnn_adapter import CNNDetectionAdapter
from .universal_adapter import UniversalFakeDetectAdapter
from .hf_adapter import HuggingFaceAdapter
from .aide_adapter import AIDEAdapter
from .doctamper_adapter import DocTamperAdapter
from .mvss_adapter import MVSSAdapter
from .ocr_noise_adapter import OCRNoiseAdapter
from .safe_adapter import SAFEAdapter
from .mirror_adapter import MIRRORAdapter
from .nfa_vit_adapter import NFAViTAdapter
from .doctamper_ai_adapter import DocTamperAIAdapter
from .ocr_noise_ai_adapter import OCRNoiseAIAdapter

__all__ = [
    'BaseDetector',
    'DetectionResult',
    'CNNDetectionAdapter',
    'UniversalFakeDetectAdapter',
    'HuggingFaceAdapter',
    'AIDEAdapter',
    'DocTamperAdapter',
    'MVSSAdapter',
    'OCRNoiseAdapter',
    'SAFEAdapter',
    'MIRRORAdapter',
    'NFAViTAdapter',
    'DocTamperAIAdapter',
    'OCRNoiseAIAdapter'
]
