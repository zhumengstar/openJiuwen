from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urljoin
import json
import threading
import pytest
from dialogue_management_builder.model_port import ChatModel, ModelFailure


@pytest.fixture
def endpoint():
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def handle_post(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            requests.append((dict(self.headers), body))
            payload = {
                "model": "synthetic-flash",
                "usage": {"prompt_tokens": 15, "completion_tokens": 4},
                "choices": [{"message": {"content": json.dumps({"reply": "你好"})}}],
            }
            if self.path == "/bad/chat/completions":
                payload["choices"][0]["message"]["content"] = "invalid json"
            data = json.dumps(payload).encode()
            self.send_response(200)
            self.end_headers()
            self.wfile.write(data)

        do_POST = handle_post

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{server.server_port}", requests
    server.shutdown()
    server.server_close()


def test_actual_http_headers_and_receipt(endpoint):
    base, calls = endpoint
    result, receipt = ChatModel(
        base, "synthetic-flash", "__YOUR_API_KEY__", {"userId": "synthetic-user"}
    ).complete([])
    assert result["reply"] == "你好"
    assert receipt["usage"]["prompt_tokens"] == 15
    assert receipt["actual_model"] == "synthetic-flash"
    assert calls[0][0]["Authorization"] == " ".join(("Bearer", "__YOUR_API_KEY__"))
    assert calls[0][1]["thinking"] == {"type": "disabled"}
    assert "__YOUR_API_KEY__" not in json.dumps(receipt)


def test_invalid_json_keeps_call_receipt(endpoint):
    base, _ = endpoint
    with pytest.raises(ModelFailure) as failure:
        ChatModel(urljoin(base, "/bad"), "synthetic-flash", "key").complete([])
    assert failure.value.receipt["calls"] == 1
    assert failure.value.receipt["elapsed_ms"] >= 0
    assert str(failure.value) == "model-output-invalid"


def test_environment_binding(monkeypatch):
    monkeypatch.setenv("DIALOGUE_MODEL_BASE_URL", "https://model.example.invalid")
    monkeypatch.setenv("DIALOGUE_MODEL_NAME", "synthetic-flash")
    monkeypatch.setenv("DIALOGUE_MODEL_API_KEY", "__YOUR_API_KEY__")
    monkeypatch.setenv(
        "DIALOGUE_MODEL_HEADER_ENV_BINDINGS", '{"userId":"SYNTHETIC_USER"}'
    )
    monkeypatch.setenv("SYNTHETIC_USER", "test-user")
    assert ChatModel.from_environment().headers["userId"] == "test-user"
    assert "__YOUR_API_KEY__" not in repr(ChatModel.from_environment())


def test_no_pro_or_bad_headers():
    with pytest.raises(ValueError):
        ChatModel("https://example.invalid", "deepseek-pro", "key")
    with pytest.raises(ValueError):
        ChatModel("https://example.invalid", "flash", "key", {"x": "bad\r\nheader"})


@pytest.mark.parametrize("base", ["http://example.invalid", "http://192.0.2.1:8000", "http://localhost.evil.invalid"])
def test_external_model_requires_https(base):
    with pytest.raises(ValueError, match="invalid-model-address"):
        ChatModel(base, "synthetic-flash", "__YOUR_API_KEY__")


def test_external_https_and_loopback_http_are_accepted():
    for base in ("https://example.invalid", "http://127.0.0.1:8000", "http://[::1]:8000"):
        assert ChatModel(base, "synthetic-flash", "__YOUR_API_KEY__").base_url == base


def test_model_configuration_requires_explicit_address(monkeypatch):
    monkeypatch.delenv("DIALOGUE_MODEL_BASE_URL", raising=False)
    monkeypatch.setenv("DIALOGUE_MODEL_NAME", "synthetic-flash")
    monkeypatch.setenv("DIALOGUE_MODEL_API_KEY", "__YOUR_API_KEY__")
    assert ChatModel.from_environment() is None
