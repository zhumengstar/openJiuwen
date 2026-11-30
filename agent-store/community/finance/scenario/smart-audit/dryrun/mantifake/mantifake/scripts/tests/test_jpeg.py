import logging
import os
open('bad.jpg', 'wb').write(b'\xff\xd8\xff\xdb\x00\x00\x00\x00\x00')
import jpegio
from PIL import Image
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

try:
    jpegio.read('bad.jpg')
except Exception as e:
    logger.warning('jpegio failed: %s', e)
try:
    Image.open('bad.jpg').convert('RGB')
except Exception as e:
    logger.warning('Image.open failed: %s %s', type(e).__name__, e)
