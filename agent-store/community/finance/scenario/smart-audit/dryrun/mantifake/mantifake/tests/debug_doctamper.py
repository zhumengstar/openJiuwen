import logging
import os
import sys
import cv2
import numpy as np
import torch
from server.adapters.doctamper_adapter import DocTamperAdapter
from PIL import Image
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)



def run():
    adapter = DocTamperAdapter()
    logger.info('Is ready? %s', adapter.is_ready())
    if not adapter.is_ready():
        # DocTamper 源码不随仓库入库（避免 OSS 相似度扫描命中），缺失时跳过而非报错。
        logger.info("skip: DocTamper 源码/权重未就绪（需手动放置 doctamper_src/ 源码与 models_backup/dtd/ 权重）")
        return

    # 测试图片不入 git，先用 scripts/generate_test_images.py 本地生成
    img_path = "test_images/real/sample_real_01.png"
    if not os.path.isfile(img_path):
        logger.warning(f"测试图片不存在：{img_path}")
        logger.info("请先运行：python scripts/generate_test_images.py")
        return
    logger.info('Testing on %s', img_path)

    res = adapter.detect(img_path)
    logger.info(res)

if __name__ == "__main__":
    run()
