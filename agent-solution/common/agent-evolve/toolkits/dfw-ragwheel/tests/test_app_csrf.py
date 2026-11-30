from __future__ import annotations

import re

from web.app import create_app


def _extract_csrf_token(html: str) -> str:
    match = re.search(r'name="csrf-token"\s+content="([^"]*)"', html)
    assert match is not None, "page must render csrf-token meta"
    return match.group(1)


def test_csrf_protect_is_initialized() -> None:
    app = create_app()
    assert "csrf" in app.extensions


def test_csrf_token_is_non_empty() -> None:
    app = create_app()
    client = app.test_client()
    response = client.get("/")
    assert response.status_code == 200
    token = _extract_csrf_token(response.get_data(as_text=True))
    assert token, "csrf_token must not be empty"


def test_post_without_csrf_is_rejected() -> None:
    app = create_app()
    client = app.test_client()
    response = client.post("/api/upload")
    assert response.status_code in {400, 403}


def test_post_with_csrf_header_is_not_csrf_error() -> None:
    app = create_app()
    client = app.test_client()
    page = client.get("/")
    token = _extract_csrf_token(page.get_data(as_text=True))
    response = client.post("/api/upload", headers={"X-CSRFToken": token})
    payload = response.get_json()
    assert response.status_code == 200
    assert payload is not None
    assert payload["success"] is False
    assert "CSRF" not in payload.get("message", "")
