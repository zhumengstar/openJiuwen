"""手动调试脚本：查看 OCR/DocTamper 的 BBox 输出（非 pytest 套件）。

用法：准备一张样图放 uploads/ 下，命名为 __SAMPLE_IMAGE__.jpg，再运行本脚本。
"""
import logging
import sys
sys.path.append('.')
from server.adapters.ocr_noise_adapter import OCRNoiseAdapter
from server.adapters.doctamper_adapter import DocTamperDetector
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


_SAMPLE = "uploads/__SAMPLE_IMAGE__.jpg"

adapter = OCRNoiseAdapter()
res = adapter.detect(_SAMPLE)
logger.info("OCR BBoxes:")
for b in res.tampered_bboxes:
    logger.info(b)

adapter2 = DocTamperDetector(model_path="models/doctamper_src/weights/doctamper_v1.pth")
res2 = adapter2.detect(_SAMPLE)
logger.info("DocTamper BBoxes:")
for b in res2.tampered_bboxes:
    logger.info(b)
