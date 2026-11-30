import logging
import cv2
import numpy as np
from PIL import Image
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)



def pad_image(image_path):
    orig_img = Image.open(image_path).convert('RGB')
    orig_cv = np.array(orig_img)
    orig_h, orig_w = orig_cv.shape[:2]
    max_side = max(orig_w, orig_h)
    pad_size = ((max_side + 255) // 256) * 256
    
    pad_w = pad_size - orig_w
    pad_h = pad_size - orig_h
    
    # Replicate border
    padded_cv = cv2.copyMakeBorder(orig_cv, 0, pad_h, 0, pad_w, cv2.BORDER_REPLICATE)
    
    im_rgb = Image.fromarray(padded_cv)
    return im_rgb

if __name__ == '__main__':
    logger.info("Padding script ready")
