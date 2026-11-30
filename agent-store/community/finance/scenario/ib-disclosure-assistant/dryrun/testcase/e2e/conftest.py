import os
import urllib.parse
import urllib.request

import pytest


@pytest.fixture(scope="session")
def base_url():
    url = os.environ.get("IBD_DRYRUN_URL", "http://127.0.0.1:8120").rstrip("/")
    health = urllib.parse.urljoin(url + "/", "health")
    try:
        with urllib.request.urlopen(health, timeout=2) as r:
            if r.status != 200:
                pytest.skip("health not 200")
    except Exception as ex:
        pytest.skip(f"dryrun not up: {ex}")
    return url
