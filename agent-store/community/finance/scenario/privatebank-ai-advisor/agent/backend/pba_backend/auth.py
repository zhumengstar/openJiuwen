# -*- coding: utf-8 -*-
"""认证（REQ-0038/0064）：JWT 会话、PBKDF2 密码、四演示账户安全初始化。

密码来自环境变量或本地 .secrets/initial_passwords.json（首次生成），不入源码/报告。
"""
from __future__ import annotations

import hashlib
import json
import os
import secrets
import time
from pathlib import Path

import jwt
from fastapi import Depends, Request
from pydantic import BaseModel

from .config import PROJECT_ROOT, get_settings
from .db import AuditEntry, RevokedToken, User, db_session
from .errors import UnauthorizedError

DEMO_ACCOUNTS = (
    ("admin", "admin", "管理员（演示超集）"),
    ("reviewer01", "reviewer", "技术治理复核"),
    ("expert01", "expert", "投资/估值专家"),
    ("publisher01", "publisher", "发布员"),
)

PBKDF2_ITERATIONS = 120_000


def hash_password(password: str, salt: str | None = None) -> str:
    salt = salt or secrets.token_hex(16)
    dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt.encode("utf-8"), PBKDF2_ITERATIONS)
    return f"pbkdf2_sha256${PBKDF2_ITERATIONS}${salt}${dk.hex()}"


def verify_password(password: str, stored: str) -> bool:
    try:
        _algo, _iters, salt, expected = stored.split("$")
        dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt.encode("utf-8"), int(_iters))
        return secrets.compare_digest(dk.hex(), expected)
    except Exception:  # noqa: BLE001
        return False


class Principal(BaseModel):
    """认证主体：只从 token 解析，拒绝请求体伪造（REQ-0064）。"""

    username: str
    role: str
    display_name: str = ""


def _initial_passwords_path() -> Path:
    return PROJECT_ROOT / ".secrets" / "initial_passwords.json"


def read_initial_passwords() -> dict[str, str]:
    """读取/生成四账户初始密码。优先级：环境变量 > 已生成文件 > 首次随机生成并落盘。"""
    path = _initial_passwords_path()
    passwords: dict[str, str] = {}
    if path.exists():
        try:
            passwords = json.loads(path.read_text(encoding="utf-8"))
        except Exception:  # noqa: BLE001
            passwords = {}
    for username, _role, _dn in DEMO_ACCOUNTS:
        env_key = f"PBA_PWD_{username.upper()}"
        if os.getenv(env_key):
            passwords[username] = os.environ[env_key]
    changed = False
    for username, _role, _dn in DEMO_ACCOUNTS:
        if username not in passwords:
            passwords[username] = secrets.token_urlsafe(12)
            changed = True
    if changed:
        path.parent.mkdir(exist_ok=True)
        path.write_text(json.dumps(passwords, ensure_ascii=False, indent=2), encoding="utf-8")
    return passwords


def ensure_demo_accounts() -> int:
    """幂等创建四演示账户；密码 PBKDF2 哈希后存储。返回创建/保留数量。"""
    passwords = read_initial_passwords()
    created = 0
    with db_session() as session:
        for username, role, display in DEMO_ACCOUNTS:
            existing = session.query(User).filter(User.username == username).first()
            if existing is None:
                session.add(
                    User(
                        username=username,
                        password_hash=hash_password(passwords[username]),
                        role=role,
                        display_name=display,
                    )
                )
                created += 1
        session.commit()
    return created


def issue_token(principal: Principal) -> str:
    settings = get_settings()
    now = int(time.time())
    payload = {
        "sub": principal.username,
        "role": principal.role,
        "name": principal.display_name,
        "jti": secrets.token_hex(16),  # 服务端可撤销的令牌唯一标识（G17）
        "iat": now,
        "exp": now + settings.session_ttl_seconds,
    }
    return jwt.encode(payload, settings.ensure_jwt_secret(), algorithm=settings.jwt_algorithm)


def revoke_token(token: str, reason: str = "logout") -> None:
    """服务端撤销令牌（G17/REQ-0038/0068）：jti 入黑名单，撤销后立即失效。"""
    settings = get_settings()
    try:
        payload = jwt.decode(token, settings.ensure_jwt_secret(), algorithms=[settings.jwt_algorithm])
    except jwt.InvalidTokenError:
        return  # 无效令牌无需撤销
    jti = payload.get("jti")
    if not jti:
        return
    with db_session() as session:
        existing = session.get(RevokedToken, jti)
        if existing is None:
            session.add(RevokedToken(jti=jti, username=payload.get("sub", ""), reason=reason))
            session.commit()


def is_token_revoked(jti: str | None) -> bool:
    if not jti:
        return False
    with db_session() as session:
        return session.get(RevokedToken, jti) is not None


def parse_token(token: str) -> Principal:
    settings = get_settings()
    try:
        payload = jwt.decode(token, settings.ensure_jwt_secret(), algorithms=[settings.jwt_algorithm])
    except jwt.ExpiredSignatureError as e:
        raise UnauthorizedError("会话已过期，请重新登录") from e
    except jwt.InvalidTokenError as e:
        raise UnauthorizedError("无效会话令牌") from e
    if is_token_revoked(payload.get("jti")):
        raise UnauthorizedError("会话已撤销，请重新登录")
    return Principal(
        username=payload.get("sub", ""),
        role=payload.get("role", ""),
        display_name=payload.get("name", ""),
    )


def _extract_token(request: Request) -> str | None:
    auth = request.headers.get("authorization", "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return None


def current_principal(request: Request) -> Principal:
    token = _extract_token(request)
    if not token:
        raise UnauthorizedError("缺少认证令牌")
    return parse_token(token)


def require_principal(request: Request) -> Principal:
    return current_principal(request)


def audit(session, actor: str, action: str, entity_type: str, entity_id: str, **kwargs) -> None:
    """写 append-only 审计（REQ-0066）：hash 链——每条含前条 self_hash。"""
    prev = session.query(AuditEntry).order_by(AuditEntry.id.desc()).first()
    prev_hash = prev.self_hash if prev is not None else ""
    entry = AuditEntry(
        actor=actor,
        action=action,
        entity_type=entity_type,
        entity_id=entity_id,
        old_ref=kwargs.get("old_ref"),
        new_ref=kwargs.get("new_ref"),
        reason=kwargs.get("reason"),
        request_id=kwargs.get("request_id"),
        payload_safe=AuditEntry.encode_payload(kwargs.get("payload_safe", {})),
        prev_hash=prev_hash,
    )
    entry.self_hash = _audit_hash(entry)
    session.add(entry)


def _audit_hash(entry: AuditEntry) -> str:
    material = "|".join(
        [
            str(entry.prev_hash or ""),
            entry.at,
            entry.actor,
            entry.action,
            entry.entity_type,
            entry.entity_id,
            str(entry.old_ref or ""),
            str(entry.new_ref or ""),
            str(entry.reason or ""),
            str(entry.request_id or ""),
            entry.payload_safe or "",
        ]
    )
    return "sha256:" + hashlib.sha256(material.encode("utf-8")).hexdigest()


def verify_audit_chain(session) -> dict:
    """审计链完整性校验（REQ-0066 篡改/删除可检测）。只读，不改数据。"""
    rows = session.query(AuditEntry).order_by(AuditEntry.id.asc()).all()
    prev_hash = ""
    broken: list[dict] = []
    expected_id = None
    for r in rows:
        if expected_id is not None and r.id != expected_id:
            broken.append({"id": r.id, "issue": "id_gap_or_delete", "detail": f"期望 id={expected_id}，实际 {r.id}"})
        expected_id = (r.id + 1) if r.id is not None else None
        if r.prev_hash != prev_hash:
            broken.append({"id": r.id, "issue": "prev_hash_mismatch",
                          "detail": f"prev_hash={r.prev_hash!r}，期望 {prev_hash!r}"})
        if _audit_hash(r) != r.self_hash:
            broken.append({"id": r.id, "issue": "self_hash_mismatch", "detail": "记录内容与自哈希不符（可能被篡改）"})
        prev_hash = r.self_hash
    return {"total": len(rows), "intact": not broken, "broken": broken[:20]}
