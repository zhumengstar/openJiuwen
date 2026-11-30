import logging
import os
import pickle
import numpy as np
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


_QTB_PATH = 'server/models/doctamper_src/qt_table.pk'
if not os.path.isfile(_QTB_PATH):
    # DocTamper 源码不随仓库入库（避免 OSS 相似度扫描命中），缺失时跳过而非报错。
    logger.warning(f'skip: DocTamper 源码未就绪（{_QTB_PATH} 不存在，需手动放置 doctamper_src/ 源码）')
else:
    with open(_QTB_PATH, 'rb') as f:
        pks = pickle.load(f)
    QUALITY = 95
    qtb = pks[QUALITY]
    logger.info(np.array(qtb).shape)
    logger.info(qtb)
