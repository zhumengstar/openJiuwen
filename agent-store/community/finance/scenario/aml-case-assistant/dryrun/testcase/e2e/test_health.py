import json
import urllib.parse
import urllib.request


def test_health(base_url):
    health = urllib.parse.urljoin(base_url + "/", "health")
    with urllib.request.urlopen(health, timeout=5) as r:
        data = json.loads(r.read().decode("utf-8"))
    assert data.get("status") in ("ok", "degraded")
