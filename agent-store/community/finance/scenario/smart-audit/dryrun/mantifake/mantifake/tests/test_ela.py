import logging
import cv2
import numpy as np
import easyocr
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


IMG_PATH = '/app/uploads/__SAMPLE_IMAGE__.jpg'
orig_img = cv2.imread(IMG_PATH)
if orig_img is None:
    raise FileNotFoundError(f"Cannot read image: {IMG_PATH}")

# 1. Generate ELA
_, encimg = cv2.imencode('.jpg', orig_img, [int(cv2.IMWRITE_JPEG_QUALITY), 90])
recomp = cv2.imdecode(encimg, 1)
ela = cv2.absdiff(orig_img, recomp)
ela_gray = cv2.cvtColor(ela, cv2.COLOR_BGR2GRAY)

# 2. OCR
reader = easyocr.Reader(['ch_sim', 'en'], gpu=False)
results = reader.readtext(IMG_PATH)

logger.info("OCR Boxes ELA Means:")
means = []
for bbox, text, conf in results:
    pts = np.array(bbox, dtype=np.int32)
    x, y, w, h = cv2.boundingRect(pts)
    roi = ela_gray[y:y + h, x:x + w]
    if roi.size > 0:
        mean_val = roi.mean()
        means.append(mean_val)

median = np.median(means)
mad = np.median(np.abs(means - median))

for i, (bbox, text, conf) in enumerate(results):
    z_score = 0
    if mad > 0:
        z_score = 0.6745 * (means[i] - median) / mad
    logger.info(f"Text: {text[:10]:<10} | Mean ELA: {means[i]:.2f} | Z-Score: {z_score:.2f}")

