import logging
import os
import shutil
import zipfile

import requests
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


urls = {
    'craft_mlt_25k.zip': 'https://github.com/JaidedAI/EasyOCR/releases/download/pre-v1.1.6/craft_mlt_25k.zip',
    'zh_sim_g2.zip': 'https://github.com/JaidedAI/EasyOCR/releases/download/v1.3/zh_sim_g2.zip',
    'english_g2.zip': 'https://github.com/JaidedAI/EasyOCR/releases/download/v1.3/english_g2.zip'
}

dest_dir = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'models_backup', 'easyocr')
os.makedirs(dest_dir, exist_ok=True)


def download_file(remote_url, dest_path):
    headers = {}
    if os.path.exists(dest_path):
        headers['Range'] = f'bytes={os.path.getsize(dest_path)}-'

    try:
        with requests.get(remote_url, headers=headers, stream=True, timeout=10) as r:
            if r.status_code == 416: # Range not satisfiable (already fully downloaded)
                return True
            if r.status_code not in [200, 206]:
                logger.warning(f"Failed: {r.status_code}")
                return False
                
            mode = 'ab' if r.status_code == 206 else 'wb'
            with open(dest_path, mode) as f:
                for chunk in r.iter_content(chunk_size=8192):
                    if chunk:
                        f.write(chunk)
        return True
    except Exception as e:
        logger.warning(f"Error: {e}")
        return False

for name, url in urls.items():
    zip_path = os.path.join(dest_dir, name)
    logger.info(f"Downloading {name}...")
    success = False
    for i in range(10): # Retry up to 10 times
        if download_file(url, zip_path):
            try:
                with zipfile.ZipFile(zip_path, 'r') as zip_ref:
                    if zip_ref.testzip() is None:
                        success = True
                        break
            except (zipfile.BadZipFile, OSError):
                pass
        logger.info(f"Retry {i+1} for {name}...")
    
    if success:
        logger.info(f"Extracting {name}...")
        with zipfile.ZipFile(zip_path, 'r') as zip_ref:
            zip_ref.extractall(dest_dir)
    else:
        logger.warning(f"Failed to download {name} completely.")
