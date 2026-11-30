# pylint: disable=no-use-sys-path-insert
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
FAQ = os.path.join(REPO, "agent", "faq-retrieval")

for p in (os.path.join(FAQ, "retrieval_api", "opensearch"), os.path.join(FAQ, "retrieval_api"), FAQ):
    if p not in sys.path:
        sys.path.insert(0, p)

os.environ.setdefault("OPENSEARCH_HOST", "fake_host")
os.environ.setdefault("OPENSEARCH_PORT", "9200")
os.environ.setdefault("OPENSEARCH_USER", "admin")
os.environ.setdefault("OPENSEARCH_PASSWORD", "fake_pass")
