import logging
import cv2
import numpy as np
from adapters.doctamper_adapter import DocTamperAdapter
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


adapter = DocTamperAdapter()
if not adapter.is_ready():
    # DocTamper 源码不随仓库入库（避免 OSS 相似度扫描命中），缺失时跳过而非报错。
    logger.info('skip: DocTamper 源码/权重未就绪（需手动放置 doctamper_src/ 源码与 models_backup/dtd/ 权重）')
else:
    images = ['uploads/__SAMPLE_IMAGE__.png', 'uploads/__SAMPLE_IMAGE__.jpg']
    for image_path in images:
        res = adapter.detect(image_path)
        logger.info(f'=== {image_path} ===')
        logger.info(f'Max Prob: {res.prob_fake}')
        if res.region_evidence:
            logger.info(f'Region Evidence: {res.region_evidence}')
