"""PaddleOCR PP-OCRv6 冒烟测试脚本（手动运行）。

用法：
    DATASET_DIR=/path/to/dataset python scripts/tests/test_ocr.py
    python scripts/tests/test_ocr.py path/to/image.jpg
"""
import logging
import os
import sys

from paddleocr import PaddleOCR
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


# 路径占位化（不入库真实数据集文件名），或通过命令行参数指定
if len(sys.argv) > 1:
    _img = sys.argv[1]
else:
    _img = os.path.join(
        os.environ.get("DATASET_DIR", "__YOUR_DATASET_DIR__"),
        "__SAMPLE_DATASET_IMAGE__.jpeg",
    )

# PaddleOCR 3.x（PP-OCRv6）：用 predict()，不再支持 show_log / cls 参数
ocr = PaddleOCR(use_angle_cls=True, lang="ch")
result = ocr.predict(_img)
if result:
    r0 = result[0]
    texts = r0.get("rec_texts") if isinstance(r0, dict) else getattr(r0, "rec_texts", [])
    scores = r0.get("rec_scores") if isinstance(r0, dict) else getattr(r0, "rec_scores", [])
    logger.info(f"识别到 {len(texts) if texts else 0} 个文本框：")
    if texts:
        for t, s in zip(texts, scores):
            logger.info(f"  conf={float(s):.2f}  {t!r}")
else:
    logger.info("未识别到文本")
