# -*- coding: utf-8 -*-
"""本地演示登录：单账号口令 + HMAC 签名会话 Cookie。

- 仅授权用户可访问后端路由，避免真实模型 token 被无关人员消耗。
- 会话 Cookie 为 HttpOnly + SameSite=Lax，签名密钥来自 AUTH_SECRET；
  未配置时每个进程随机生成（重启后需重新登录）。
- AUTH_REQUIRED=auto（默认）：仅默认生产库启用；冒烟/测试使用临时库时
  自动关闭，避免测试基础设施为登录改造成百上千处。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import secrets
import time
from pathlib import Path
from typing import Optional

COOKIE_NAME = "loanagent_session"
SESSION_TTL = int(os.environ.get("AUTH_SESSION_HOURS", "12")) * 3600
# 未配置时拒绝所有登录（fail closed），凭据只存 backend/.env（已 gitignore）
USERNAME = os.environ.get("AUTH_USERNAME", "")
PASSWORD = os.environ.get("AUTH_PASSWORD", "")


def _signing_material() -> bytes:
    """会话签名材料：读 AUTH_SECRET；未配置时进程内随机生成（重启后需重新登录）。"""
    configured = os.environ.get("AUTH_SECRET", "")
    if configured:
        return configured.encode("utf-8")
    return secrets.token_hex(32).encode("utf-8")


_SIGNING_MATERIAL = _signing_material()


def _b64e(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def _b64d(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def _sign(payload: str) -> str:
    return hmac.new(_SIGNING_MATERIAL, payload.encode(),
                    hashlib.sha256).hexdigest()


def verify_credentials(username: str, password: str) -> bool:
    """未配置账号/口令时拒绝任何登录（fail closed）；常量时间比较避免长度泄漏。"""
    if not USERNAME or not PASSWORD:
        return False
    user = str(username or "")
    pwd = str(password or "")
    if not user or not pwd:
        return False
    user_ok = hmac.compare_digest(user, USERNAME)
    pwd_ok = hmac.compare_digest(pwd, PASSWORD)
    return user_ok and pwd_ok


def create_session(username: str) -> str:
    payload = json.dumps({
        "u": username,
        "exp": int(time.time()) + SESSION_TTL,
        "n": secrets.token_hex(8),
    }, separators=(",", ":")).encode()
    body = _b64e(payload)
    return f"{body}.{_sign(body)}"


def verify_session(token: Optional[str]) -> Optional[str]:
    """返回登录用户名；签名不符、过期或格式错误返回 None。"""
    if not token or "." not in token:
        return None
    body, sig = token.rsplit(".", 1)
    if not hmac.compare_digest(sig, _sign(body)):
        return None
    try:
        data = json.loads(_b64d(body))
    except Exception:
        return None
    if not isinstance(data, dict) or data.get("exp", 0) < int(time.time()):
        return None
    user = data.get("u")
    return str(user) if user else None


def auth_required(db_path: Path | str) -> bool:
    """AUTH_REQUIRED=1/0 显式控制；auto 只保护默认生产库。"""
    mode = str(os.environ.get("AUTH_REQUIRED", "auto")).strip().lower()
    if mode in ("0", "false", "no", "off"):
        return False
    if mode in ("1", "true", "yes", "on"):
        return True
    try:
        default = Path(__file__).parent / "data" / "state.db"
        return Path(db_path).resolve() == default.resolve()
    except Exception:
        return True
