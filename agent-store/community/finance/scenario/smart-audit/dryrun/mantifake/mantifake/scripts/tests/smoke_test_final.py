import logging
import os
import time
from urllib.parse import urljoin

import requests

logger = logging.getLogger(__name__)

BASE_URL = urljoin(os.environ.get('APP_BASE_URL', 'http://127.0.0.1:8080'), 'api/detect')
TEST_IMAGE = "test.jpg"


def run_smoke_test():
    # Generate a dummy valid JPEG image if not exists
    if not os.path.exists(TEST_IMAGE):
        from PIL import Image
        img = Image.new('RGB', (100, 100), color='white')
        img.save(TEST_IMAGE, format='JPEG')

    logger.info("Running smoke test on %s...", BASE_URL)

    files = {'image': open(TEST_IMAGE, 'rb')}
    data = {
        'scenario_id': 'invoice',
        'enable_official_verify': 'false',
        'enable_llm_judgement': 'false'
    }

    # Bypassing local proxies
    proxies = {
        "http": None,
        "https": None,
    }

    try:
        start_time = time.time()
        response = requests.post(BASE_URL, files=files, data=data, proxies=proxies, timeout=120)

        if response.status_code != 200:
            logger.error("Error: API returned status code %s", response.status_code)
            logger.error(response.text)
            return False

        json_resp = response.json()
        logger.info("Response received in %.1fs", time.time() - start_time)

        if json_resp.get("error"):
            logger.error("API returned an error:")
            logger.error(json_resp["error"])
            return False

        results = json_resp.get("results", [])

        # Verify specific models succeeded
        expected_models = ["DocTamper", "OCR+Laplacian (Semantic Text)", "UniversalFakeDetect"]

        all_success = True
        for model in expected_models:
            model_result = next((r for r in results if r["detector"] == model), None)
            if not model_result:
                logger.error("%s was not executed (missing from results)", model)
                all_success = False
            elif model_result["status"] == "error":
                logger.error("%s failed with error: %s", model, model_result.get('detail'))
                all_success = False
            elif model_result["status"] == "bypassed":
                logger.warning("%s was bypassed", model)
                # This could be ok depending on settings, but we expect it to run
            else:
                logger.info("%s executed successfully", model)

        if all_success:
            logger.info("SMOKE TEST PASSED: All selected models executed successfully!")
            return True
        else:
            logger.error("SMOKE TEST FAILED: Some models failed to execute.")
            return False

    except Exception as e:
        logger.error("Test failed due to exception: %s", e)
        return False


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    run_smoke_test()
