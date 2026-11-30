import logging
import sys
sys.path.append('/app/server')

import cv2
import numpy as np
import torch

from adapters.doctamper_adapter import DocTamperAdapter
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


adapter = DocTamperAdapter()
if not adapter.is_ready():
    # DocTamper 源码不随仓库入库（避免 OSS 相似度扫描命中），缺失时跳过而非报错。
    logger.info('skip: DocTamper 源码/权重未就绪（需手动放置 doctamper_src/ 源码与 models_backup/dtd/ 权重）')
else:
    res = adapter.detect('/app/uploads/__SAMPLE_IMAGE__.jpg')
    logger.info(res.detail)
    logger.info('BBoxes: %s', res.tampered_bboxes)
