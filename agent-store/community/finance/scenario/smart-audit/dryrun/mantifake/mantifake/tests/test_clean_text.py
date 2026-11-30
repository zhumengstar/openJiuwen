import logging
import cv2
import numpy as np
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


IMG_PATH = '/app/uploads/__SAMPLE_IMAGE__.jpg'
img = cv2.imread(IMG_PATH)
gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)

# Find text-like regions using morphology
mser = cv2.MSER_create()
regions, _ = mser.detectRegions(gray)
hulls = [cv2.convexHull(p.reshape(-1, 1, 2)) for p in regions]
mask = np.zeros_like(gray)
cv2.fillPoly(mask, hulls, 255)

# Dilate to merge characters into words/lines
kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (15, 5))
dilated = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)

contours, _ = cv2.findContours(dilated, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

# Compute Laplacian for noise estimation
laplacian = cv2.Laplacian(gray, cv2.CV_64F)
lap_abs = np.absolute(laplacian)

bboxes = []
for cnt in contours:
    x, y, w, h = cv2.boundingRect(cnt)
    if w < 20 or h < 10 or w * h > 0.3 * gray.size:
        continue
    roi = lap_abs[y:y + h, x:x + w]
    mean_noise = np.mean(roi)
    std_noise = np.std(roi)
    bboxes.append({"bbox": [x, y, w, h], "mean": mean_noise, "std": std_noise})

# We are looking for text that has ABNORMALLY LOW or HIGH noise compared to other text
means = [b["mean"] for b in bboxes]
median_mean = np.median(means)
mad_mean = np.median(np.abs(means - median_mean))

logger.info(f"Median Text Laplacian Mean: {median_mean:.2f}, MAD: {mad_mean:.2f}")

bboxes.sort(key=lambda b: abs(b["mean"] - median_mean), reverse=True)
for i, b in enumerate(bboxes[:10]):
    z = (b["mean"] - median_mean) / (mad_mean + 1e-6)
    logger.info(f"Rank {i}: {b['bbox']} | Mean: {b['mean']:.2f} | Z-Score: {z:.2f}")
