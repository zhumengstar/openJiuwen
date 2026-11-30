import logging
import os
import sys

# 测试脚本路径占位化（不入库真实上传文件名与模型权重路径）
sys.path.append(os.environ.get("CONTAINER_ROOT", "/app"))
from server.adapters.ocr_noise_adapter import OCRNoiseAdapter  # noqa: E402
from server.adapters.doctamper_adapter import DocTamperDetector
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)
  # noqa: E402

_UPLOAD_SAMPLE = os.path.join(
    os.environ.get("UPLOAD_DIR", "uploads"), "__SAMPLE_UPLOAD_IMAGE__.jpg"
)
_MODEL_WEIGHT = os.environ.get(
    "DOCTAMPER_WEIGHT", "models/__YOUR_MODEL_WEIGHT_PATH__"
)

adapter = OCRNoiseAdapter()
res = adapter.detect(_UPLOAD_SAMPLE)
logger.info("OCR BBoxes:")
for b in res.tampered_bboxes:
    logger.info(b)

adapter2 = DocTamperDetector(model_path=_MODEL_WEIGHT)
res2 = adapter2.detect(_UPLOAD_SAMPLE)
logger.info("DocTamper BBoxes:")
for b in res2.tampered_bboxes:
    logger.info(b)
