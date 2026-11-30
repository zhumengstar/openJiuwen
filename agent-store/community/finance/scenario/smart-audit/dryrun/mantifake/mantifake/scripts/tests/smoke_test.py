import logging
import os
import time
from urllib.parse import urljoin

import requests

logger = logging.getLogger(__name__)

BASE_URL = urljoin(os.environ.get('APP_BASE_URL', 'http://127.0.0.1:8080'), 'api/detect')
TEST_IMAGE = 'test_input.jpg'


def main():
    if not os.path.exists(TEST_IMAGE):
        logger.error("Error: %s not found", TEST_IMAGE)
        exit(1)

    files = {'image': open(TEST_IMAGE, 'rb')}
    data = {
        'scenario_id': 'invoice',
        'enable_official_verify': 'false',
        'enable_llm_judgement': 'false'
    }

    logger.info("Running smoke test...")
    start = time.time()
    response = requests.post(BASE_URL, files=files, data=data)
    logger.info("Took %.2fs", time.time() - start)

    if response.status_code == 200:
        res = response.json()
        logger.info("Success. Detector results:")
        for d in res.get('detector_results', []):
            logger.info(" - %s: %s (Error: %s)",
                        d['detector_name'], d.get('verdict'),
                        d.get('detail') if d.get('verdict') == 'uncertain' else 'None')
    else:
        logger.error("Failed with status code %s %s", response.status_code, response.text)


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO)
    main()
