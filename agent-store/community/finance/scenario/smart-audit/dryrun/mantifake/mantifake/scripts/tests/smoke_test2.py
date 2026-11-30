import json
import logging
import os
from urllib.parse import urljoin

import requests

logger = logging.getLogger(__name__)

BASE_URL = urljoin(os.environ.get('APP_BASE_URL', 'http://127.0.0.1:8080'), 'api/detect')
TEST_IMAGE = 'test_input.jpg'


def main():
    files = {'image': open(TEST_IMAGE, 'rb')}
    data = {
        'scenario_id': 'invoice',
        'enable_official_verify': 'false',
        'enable_llm_judgement': 'false'
    }
    response = requests.post(BASE_URL, files=files, data=data)
    logger.info(json.dumps(response.json(), indent=2, ensure_ascii=False))


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO)
    main()
