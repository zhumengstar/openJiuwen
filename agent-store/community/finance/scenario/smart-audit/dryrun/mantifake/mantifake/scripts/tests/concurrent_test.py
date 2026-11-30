import concurrent.futures
import logging
import os
from urllib.parse import urljoin

import requests

logger = logging.getLogger(__name__)

BASE_URL = urljoin(os.environ.get('APP_BASE_URL', 'http://127.0.0.1:8080'), 'api/detect')


def upload(idx):
    files = {'image': open('test_input.jpg', 'rb')}
    data = {'scenario_id': 'invoice', 'enable_official_verify': 'false', 'enable_llm_judgement': 'false'}
    response = requests.post(BASE_URL, files=files, data=data)
    return response.json()


def main():
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        futures = [executor.submit(upload, i) for i in range(2)]
        for f in futures:
            logger.info(f.result().get('detector_results'))


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    main()
