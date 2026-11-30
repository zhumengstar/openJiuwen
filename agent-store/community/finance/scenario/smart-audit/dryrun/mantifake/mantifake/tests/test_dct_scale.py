import logging
import numpy as np
import cv2
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

try:
    from scipy.fftpack import dctn
except ImportError:
    pass

block = np.random.rand(8, 8) * 255 - 128

# OpenCV DCT
cv2_dct = cv2.dct(block.astype(np.float32))

# Scipy DCT
scipy_dct = dctn(block, type=2, norm='ortho')

logger.info('Max diff: %s', np.max(np.abs(cv2_dct - scipy_dct)))
