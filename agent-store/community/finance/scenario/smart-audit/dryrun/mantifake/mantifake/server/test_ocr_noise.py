import logging
import sys
import json
import time
from adapters.ocr_noise_adapter import OCRNoiseAdapter
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


IMG_PATH = '/app/uploads/__SAMPLE_IMAGE__.jpg'
adapter = OCRNoiseAdapter()

t0 = time.time()
result = adapter.detect(IMG_PATH)
t1 = time.time()

logger.info("Result:")
logger.info(f"Verdict: {result.verdict}")
logger.info(f"Prob: {result.prob_fake}")
logger.info(f"Detail: {result.detail}")
logger.info(f"Tampered Bboxes: {result.tampered_bboxes}")
logger.info(f"Elapsed: {t1 - t0:.2f}s")
