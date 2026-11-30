"""手动调试脚本：探测 PaddleOCR predict() 返回结构（非 pytest 套件）。

用法：准备一张样图放 uploads/ 下，命名为 __SAMPLE_IMAGE__.png，再运行本脚本。
"""
import logging
import os
from paddleocr import PaddleOCR
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

ocr = PaddleOCR(use_textline_orientation=True, lang="ch")
_sample = os.path.join(os.environ.get("UPLOAD_DIR", "uploads"), "__SAMPLE_IMAGE__.png")
result = list(ocr.predict(_sample))[0]
logger.info('KEYS: %s', result.keys())
logger.info('dt_polys length: %s', len(result.get("dt_polys", [])))
logger.info('rec_texts key exists? %s', "rec_texts" in result)
logger.info('rec_text key exists? %s', "rec_text" in result)
if "rec_text" in result:
    logger.info('rec_text length: %s', len(result["rec_text"]))
    logger.info('First 3 rec_text: %s', result["rec_text"][:3])
if "rec_texts" in result:
    logger.info('rec_texts length: %s', len(result["rec_texts"]))
    logger.info('First 3 rec_texts: %s', result["rec_texts"][:3])
