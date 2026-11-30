"""WebUI 视觉刷新不得改变既有浏览器交互契约。"""

from __future__ import annotations

import hashlib
from pathlib import Path

FRONTEND_DIR = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
APP_JS_SHA256 = "5aca13ac40fbe5c0e0bcb6ba96e095fadef9aced1fed8ac1721a671d0e1fea60"


def test_javascript_bundle_is_unchanged() -> None:
    """视觉刷新不修改请求、会话、SSE 或工作区行为。"""
    digest = hashlib.sha256((FRONTEND_DIR / "app.js").read_bytes()).hexdigest()
    assert digest == APP_JS_SHA256


def test_required_dom_anchors_remain_unique() -> None:
    html = (FRONTEND_DIR / "index.html").read_text(encoding="utf-8")
    required_ids = (
        "session-list",
        "new-session-btn",
        "chat-history",
        "chat-input",
        "upload-btn",
        "upload-input",
        "send-btn",
        "cancel-btn",
        "workspace-tree",
        "workspace-refresh",
    )
    required_regions = (
        "session-nav",
        "chat",
        "workspace",
        "eval-fix",
        "current-agent",
        "sse-state",
    )

    for anchor in required_ids:
        assert html.count(f'id="{anchor}"') == 1, anchor
    for region in required_regions:
        assert html.count(f'data-region="{region}"') == 1, region


def test_finance_workspace_visual_tokens_are_explicit() -> None:
    css = (FRONTEND_DIR / "styles.css").read_text(encoding="utf-8")
    for token in ("--navy:", "--paper:", "--card:", "--green:"):
        assert token in css
    assert "grid-template-columns: 260px minmax(640px, 1fr) 360px" in css
