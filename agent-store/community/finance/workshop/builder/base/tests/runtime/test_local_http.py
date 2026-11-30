"""Controlled local HTTP transport must not forward Candidate requests."""

import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from finance_builder_base.runtime import open_managed_endpoint


@pytest.mark.parametrize("method", ["GET", "POST"])
@pytest.mark.parametrize("status", [301, 302, 303, 307, 308])
def test_managed_endpoint_rejects_redirect_without_contacting_destination(method, status):
    hits = []

    class Destination(BaseHTTPRequestHandler):
        """Record requests that should never reach the redirect destination."""

        def handle_get(self):
            hits.append("GET")
            self.send_response(200)
            self.end_headers()

        def handle_post(self):
            hits.append("POST")
            self.send_response(200)
            self.end_headers()

        do_GET = handle_get
        do_POST = handle_post

        @staticmethod
        def log_message(*args):
            return

    destination = ThreadingHTTPServer(("127.0.0.1", 0), Destination)
    destination_url = f"http://127.0.0.1:{destination.server_address[1]}/sink"

    class Redirect(BaseHTTPRequestHandler):
        """Return a redirect for both health and invocation requests."""

        def handle_get(self):
            self.send_response(status)
            self.send_header("Location", destination_url)
            self.end_headers()

        def handle_post(self):
            self.rfile.read(int(self.headers.get("Content-Length", "0")))
            self.handle_get()

        do_GET = handle_get
        do_POST = handle_post

        @staticmethod
        def log_message(*args):
            return

    redirect = ThreadingHTTPServer(("127.0.0.1", 0), Redirect)
    threads = [threading.Thread(target=server.serve_forever, daemon=True)
               for server in (destination, redirect)]
    for thread in threads:
        thread.start()
    try:
        url = f"http://127.0.0.1:{redirect.server_address[1]}/candidate"
        request = urllib.request.Request(
            url, data=b"synthetic" if method == "POST" else None, method=method,
            headers={"Authorization": " ".join(("Bearer", "__YOUR_TOKEN__"))},
        )
        with pytest.raises(urllib.error.HTTPError) as exc:
            open_managed_endpoint(request, timeout=3)
        assert exc.value.code == status
        assert not hits
    finally:
        for server in (redirect, destination):
            server.shutdown()
            server.server_close()
        for thread in threads:
            thread.join(timeout=3)


@pytest.mark.parametrize("url", [
    "https://127.0.0.1:1234/path",
    "http://example.invalid:1234/path",
    "http://127.0.0.1/path",
    "http://127.0.0.1:0/path",
    "http://user@127.0.0.1:1234/path",
    "http://user:__YOUR_PASSWORD__@127.0.0.1:1234/path",
])
def test_managed_endpoint_rejects_invalid_destination(url, monkeypatch):
    def reject_opener(*args, **kwargs):
        raise RuntimeError("invalid endpoint attempted to create an opener")

    monkeypatch.setattr(urllib.request, "build_opener", reject_opener)
    with pytest.raises(ValueError, match="candidate.runtime.invalid_endpoint"):
        open_managed_endpoint(url, timeout=1)
