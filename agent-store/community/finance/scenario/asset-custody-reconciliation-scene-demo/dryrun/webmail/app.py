# -*- coding: utf-8 -*-
"""Webmail MOCK — 示例邮箱风格：收件箱/已发送/草稿/已删除、未读已读。"""

from __future__ import annotations

import json
import os
import re
import secrets
from datetime import datetime
from pathlib import Path
from typing import Any

from fastapi import FastAPI, Form, HTTPException, Query, Request
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, RedirectResponse, Response
from fastapi.staticfiles import StaticFiles
from fastapi.templating import Jinja2Templates
from starlette.middleware.sessions import SessionMiddleware

BASE = Path(__file__).resolve().parent


def _resolve_mail_data() -> Path:
    env = os.environ.get("CUSTODY_DEMO_ROOT", "").strip()
    if env:
        return Path(env) / "data"
    pkg = BASE / "data"
    if pkg.exists():
        return pkg
    legacy = Path(r"/path/to/project/data")
    if legacy.exists():
        return legacy
    return pkg


MAIL_DATA = _resolve_mail_data()
MAILBOX_FILE = MAIL_DATA / "mailbox.json"
BY_INBOX_FILE = MAIL_DATA / "by_inbox.json"
READ_STATE_FILE = MAIL_DATA / "read_state.json"

SESSION_SECRET = os.environ.get("SESSION_SECRET", "__YOUR_TOKEN__")
FOLDERS = ("inbox", "unread", "draft", "sent", "trash", "junk")

app = FastAPI(title="示例邮箱 Webmail MOCK", version="0.3.0")
app.add_middleware(SessionMiddleware, secret_key=SESSION_SECRET, max_age=60 * 60 * 12)
app.mount("/static", StaticFiles(directory=str(BASE / "static")), name="static")
templates = Jinja2Templates(directory=str(BASE / "templates"))


def _load_mailbox() -> dict[str, Any]:
    if not MAILBOX_FILE.exists():
        return {"users": [], "messages": []}
    return json.loads(MAILBOX_FILE.read_text(encoding="utf-8"))


def _load_by_inbox() -> dict[str, list[dict[str, Any]]]:
    if BY_INBOX_FILE.exists():
        return json.loads(BY_INBOX_FILE.read_text(encoding="utf-8"))
    data = _load_mailbox()
    out: dict[str, list[dict[str, Any]]] = {}
    for m in data.get("messages") or []:
        out.setdefault(m["inbox"], []).append(m)
    return out


def _users_map() -> dict[str, dict[str, Any]]:
    return {u["username"]: u for u in (_load_mailbox().get("users") or [])}


def _read_state() -> dict[str, dict[str, bool]]:
    if not READ_STATE_FILE.exists():
        return {}
    return json.loads(READ_STATE_FILE.read_text(encoding="utf-8"))


def _save_read_state(state: dict[str, dict[str, bool]]) -> None:
    READ_STATE_FILE.parent.mkdir(parents=True, exist_ok=True)
    READ_STATE_FILE.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")


def _normalize_username(raw: str) -> str:
    s = (raw or "").strip()
    m = re.fullmatch(r"(?i)user-(\d{1,2})", s)
    if m:
        return f"User-{int(m.group(1)):02d}"
    if "@" in s:
        local = s.split("@", 1)[0]
        m2 = re.fullmatch(r"(?i)user-(\d{1,2})", local)
        if m2:
            return f"User-{int(m2.group(1)):02d}"
    return s


def _current_user(request: Request) -> str | None:
    return request.session.get("username")


def _user_email(username: str) -> str:
    user = _users_map().get(username) or {}
    return user.get("email") or f"{username.lower()}@custody.mock"


def _apply_read(username: str, mails: list[dict[str, Any]]) -> list[dict[str, Any]]:
    state = _read_state().get(username) or {}
    out = []
    for m in mails:
        item = dict(m)
        folder = m.get("folder") or "inbox"
        if folder == "sent":
            item["unread"] = False
        elif m["id"] in state:
            item["unread"] = not state[m["id"]]
        else:
            item["unread"] = True if folder == "inbox" else False
        out.append(item)
    return out


def _mark_read(username: str, mail_id: str) -> None:
    state = _read_state()
    state.setdefault(username, {})[mail_id] = True
    _save_read_state(state)


def _mark_unread(username: str, mail_id: str) -> None:
    state = _read_state()
    user_state = state.setdefault(username, {})
    user_state.pop(mail_id, None)
    _save_read_state(state)


@app.get("/health")
def health() -> dict[str, Any]:
    data = _load_mailbox()
    return {
        "status": "ok",
        "service": "example-webmail-mock",
        "ui": "/",
        "style": "示例邮箱",
        "mail_count": data.get("mail_count") or len(data.get("messages") or []),
        "mailpit_smtp_view": "http://127.0.0.1:8025",
    }


@app.get("/login", response_class=HTMLResponse)
def login_page(request: Request):
    if _current_user(request):
        return RedirectResponse("/", status_code=303)
    return templates.TemplateResponse(
        request,
        "login.html",
        {"error": "", "users": sorted(_users_map().keys())},
    )


@app.post("/login")
def login_submit(request: Request, username: str = Form(...), password: str = Form("")):
    uname = _normalize_username(username)
    users = _users_map()
    user = users.get(uname)
    if not user:
        return templates.TemplateResponse(
            request,
            "login.html",
            {"error": f"账号不存在：{username}", "users": sorted(users.keys())},
            status_code=400,
        )
    if (password or "") != (user.get("password") or ""):
        return templates.TemplateResponse(
            request,
            "login.html",
            {"error": "密码错误", "users": sorted(users.keys())},
            status_code=400,
        )
    request.session["username"] = uname
    request.session["csrf"] = secrets.token_hex(8)
    return RedirectResponse("/", status_code=303)


@app.get("/logout")
def logout(request: Request):
    request.session.clear()
    return RedirectResponse("/login", status_code=303)


@app.get("/", response_class=HTMLResponse)
def app_page(request: Request):
    username = _current_user(request)
    if not username:
        return RedirectResponse("/login", status_code=303)
    email = _user_email(username)
    return templates.TemplateResponse(
        request,
        "webmail.html",
        {"username": username, "email": email},
    )


@app.get("/api/v1/mailbox")
def api_mailbox(
    request: Request,
    folder: str = Query("inbox"),
    q: str = Query(""),
):
    username = _current_user(request)
    if not username:
        raise HTTPException(401, detail="未登录")
    email = _user_email(username)
    all_mails = _apply_read(username, list(_load_by_inbox().get(email) or []))
    folder = (folder or "inbox").lower()
    if folder not in FOLDERS and folder != "all":
        folder = "inbox"

    if folder == "unread":
        mails = [m for m in all_mails if (m.get("folder") or "inbox") == "inbox" and m.get("unread")]
    elif folder in ("draft", "trash", "junk"):
        mails = [m for m in all_mails if (m.get("folder") or "") == folder]
    elif folder == "sent":
        mails = [m for m in all_mails if m.get("folder") == "sent"]
    elif folder == "inbox":
        mails = [m for m in all_mails if (m.get("folder") or "inbox") == "inbox"]
    else:
        mails = all_mails

    if q:
        ql = q.lower()
        filtered = []
        for m in mails:
            search_fields = [
                m.get("subject", ""), m.get("from_addr", ""),
                m.get("to_addr", ""), m.get("portfolio_name", ""),
                m.get("attachment_name", ""),
            ]
            if any(ql in (field or "").lower() for field in search_fields):
                filtered.append(m)
        mails = filtered

    counts = {
        "inbox": sum(1 for m in all_mails if (m.get("folder") or "inbox") == "inbox"),
        "inbox_unread": sum(
            1 for m in all_mails if (m.get("folder") or "inbox") == "inbox" and m.get("unread")
        ),
        "unread": sum(
            1 for m in all_mails if (m.get("folder") or "inbox") == "inbox" and m.get("unread")
        ),
        "sent": sum(1 for m in all_mails if m.get("folder") == "sent"),
        "draft": sum(1 for m in all_mails if m.get("folder") == "draft"),
        "trash": sum(1 for m in all_mails if m.get("folder") == "trash"),
        "junk": sum(1 for m in all_mails if m.get("folder") == "junk"),
    }
    return {"folder": folder, "counts": counts, "messages": mails}


@app.get("/api/v1/mail/{mail_id}")
def api_mail_detail(request: Request, mail_id: str, mark_read: bool = Query(True)):
    username = _current_user(request)
    if not username:
        raise HTTPException(401, detail="未登录")
    email = _user_email(username)
    mails = list(_load_by_inbox().get(email) or [])
    mail = next((m for m in mails if m.get("id") == mail_id), None)
    if not mail:
        raise HTTPException(404, detail="邮件不存在")
    if mark_read and (mail.get("folder") or "inbox") == "inbox":
        _mark_read(username, mail_id)
    return _apply_read(username, [mail])[0]


@app.post("/api/v1/mail/{mail_id}/read")
def api_mark_read(request: Request, mail_id: str, unread: bool = Query(False)):
    username = _current_user(request)
    if not username:
        raise HTTPException(401, detail="未登录")
    if unread:
        _mark_unread(username, mail_id)
        return JSONResponse({"ok": True, "id": mail_id, "unread": True})
    _mark_read(username, mail_id)
    return JSONResponse({"ok": True, "id": mail_id, "unread": False})


@app.get("/attachment/{mail_id}")
def download_attachment(request: Request, mail_id: str):
    username = _current_user(request)
    if not username:
        raise HTTPException(401, detail="未登录")
    email = _user_email(username)
    mail = next((m for m in (_load_by_inbox().get(email) or []) if m.get("id") == mail_id), None)
    if not mail or not mail.get("attachment_path"):
        raise HTTPException(404, detail="无附件")
    raw = Path(mail["attachment_path"])
    candidates = [raw]
    if not raw.is_absolute():
        candidates.append(MAIL_DATA / raw)
    candidates.append(MAIL_DATA / "attachments" / raw.name)
    path = next((p for p in candidates if p.exists()), None)
    if path is None:
        raise HTTPException(404, detail="附件文件缺失")
    return FileResponse(path, filename=mail.get("attachment_name") or path.name)


# ---------------------------------------------------------------------------
# 示例邮箱-compatible API (for 示例邮箱 email client)
# ---------------------------------------------------------------------------

_token_store: dict[str, dict[str, Any]] = {}
_sid_store: dict[str, dict[str, Any]] = {}


def _soap_xml(value: str) -> str:
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\">"
        "<soap:Body>"
        f"<result>{value}</result>"
        "</soap:Body>"
        "</soap:Envelope>"
    )


def _sent_at_to_ms(sent_at: str) -> int:
    if not sent_at:
        return 0
    try:
        dt = datetime.fromisoformat(sent_at)
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


def _biz_date_to_ms(biz: str) -> int:
    if not biz or len(biz) != 8:
        return 0
    try:
        dt = datetime.strptime(biz, "%Y%m%d")
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


def _msg_to_demo_mail(m: dict[str, Any], read_flags: dict[str, bool]) -> dict[str, Any]:
    mail_id = m.get("id", "")
    folder = m.get("folder") or "inbox"

    if folder == "sent":
        is_read = True
    elif mail_id in read_flags:
        is_read = read_flags[mail_id]
    else:
        is_read = folder != "inbox"

    ts = _sent_at_to_ms(m.get("sent_at", ""))
    has_attach = bool(m.get("attachment_name"))

    return {
        "id": mail_id,
        "subject": m.get("subject", ""),
        "from": m.get("from_addr", ""),
        "to": m.get("to_addr", ""),
        "sender": m.get("from_addr", ""),
        "sentDate": ts,
        "receivedDate": ts,
        "size": len(m.get("body", "") or ""),
        "priority": 0,
        "flags": {
            "attached": has_attach,
            "read": is_read,
            "flagged": False,
        },
    }


def _read_flags_for(username: str) -> dict[str, bool]:
    state = _read_state().get(username) or {}
    return {mid: bool(v) for mid, v in state.items()}


def _mails_for_email(email: str) -> list[dict[str, Any]]:
    return list(_load_by_inbox().get(email) or [])


def _resolve_attachment(mail: dict[str, Any]) -> Path | None:
    raw = Path(mail.get("attachment_path") or "")
    candidates = []
    if raw.is_absolute():
        candidates.append(raw)
    else:
        candidates.append(MAIL_DATA / raw)
        candidates.append(MAIL_DATA / "attachments" / raw.name)
    return next((p for p in candidates if p.exists()), None)


def _find_mail_for_user(mail_id: str, email: str) -> dict[str, Any] | None:
    mails = _mails_for_email(email)
    return next((m for m in mails if m.get("id") == mail_id), None)


@app.get("/apiws/services/API2/requestToken")
def coremail_request_token(
    app_id: str = Query(...),
    secret: str = Query(...),
):
    users = _load_mailbox().get("users") or []
    user = next(
        (u for u in users if u.get("email") == app_id and u.get("password") == secret),
        None,
    )
    if not user:
        user = next(
            (u for u in users if u.get("username") == app_id and u.get("password") == secret),
            None,
        )
    if not user:
        raise HTTPException(status_code=401, detail="Invalid credentials")

    token = secrets.token_hex(16)
    _token_store[token] = {"account": app_id, "password": secret}
    return Response(content=_soap_xml(token), media_type="text/xml")


@app.get("/apiws/services/API2/userLogin")
def coremail_user_login(
    _token: str = Query(...),
    user_at_domain: str = Query(...),
):
    token_data = _token_store.pop(_token, None)
    if not token_data:
        raise HTTPException(status_code=401, detail="Invalid token")

    users = _load_mailbox().get("users") or []
    user = next((u for u in users if u.get("email") == user_at_domain), None)
    if not user:
        user = next((u for u in users if u.get("username") == user_at_domain), None)
    if not user:
        raise HTTPException(status_code=401, detail="User not found")

    sid = secrets.token_hex(16)
    _sid_store[sid] = {"username": user["username"], "email": user["email"]}
    return Response(content=_soap_xml(sid), media_type="text/xml")


def _handle_list_messages(body: dict[str, Any], username: str, email: str) -> JSONResponse:
    mails = _mails_for_email(email)
    read_flags = _read_flags_for(username)

    fid = body.get("fid", 1)
    if fid == 1:
        mails = [m for m in mails if (m.get("folder") or "inbox") == "inbox"]
    elif fid == 2:
        mails = [m for m in mails if m.get("folder") == "sent"]
    elif fid == 3:
        mails = [m for m in mails if m.get("folder") == "draft"]
    elif fid == 4:
        mails = [m for m in mails if m.get("folder") == "trash"]
    elif fid == 5:
        mails = [m for m in mails if m.get("folder") == "junk"]

    date_filter = (body.get("filter") or {}).get("receivedDate")
    if date_filter:
        date_str = str(date_filter).replace("-", "")
        mails = [m for m in mails if (m.get("biz_date") or "") == date_str]

    desc = body.get("desc", True)
    mails.sort(key=lambda m: m.get("sent_at", ""), reverse=desc)

    total = len(mails)
    start = body.get("start", 0)
    limit = body.get("limit", 100)
    page = mails[start: start + limit]

    items = [_msg_to_demo_mail(m, read_flags) for m in page]
    result: dict[str, Any] = {"code": "S_OK", "var": items}
    if body.get("returnTotal"):
        result["total"] = total
    return JSONResponse(result)


def _handle_search_messages(body: dict[str, Any], username: str, email: str) -> JSONResponse:
    mails = _mails_for_email(email)
    read_flags = _read_flags_for(username)

    pattern = (body.get("pattern") or "").strip().lower()
    conditions = body.get("conditions") or []

    subject_cond = None
    body_cond = None
    date_range = None
    for c in conditions:
        field = c.get("field", "")
        op = c.get("operator", "")
        operand = c.get("operand", "")
        if field == "subject" and op == "contains":
            subject_cond = (operand or "").lower()
        elif field == "body" and op == "contains":
            body_cond = (operand or "").lower()
        elif field == "receivedDate" and op == "in_range":
            date_range = operand

    def _match(m: dict[str, Any]) -> bool:
        if pattern:
            hay = " ".join(
                [
                    m.get("subject", ""),
                    m.get("from_addr", ""),
                    m.get("to_addr", ""),
                    m.get("body", ""),
                    m.get("portfolio_name", ""),
                    m.get("attachment_name", ""),
                ]
            ).lower()
            if pattern not in hay:
                return False
        if subject_cond and subject_cond not in (m.get("subject") or "").lower():
            return False
        if body_cond and body_cond not in (m.get("body") or "").lower():
            return False
        if date_range:
            parts = date_range.split(":", 1)
            biz = (m.get("biz_date") or "").replace("-", "")
            if len(parts) == 2:
                lo = parts[0].replace("-", "")
                hi = parts[1].replace("-", "")
                if biz < lo or biz >= hi:
                    return False
            elif parts[0]:
                lo = parts[0].replace("-", "")
                if biz != lo:
                    return False
        return True

    mails = [m for m in mails if _match(m)]
    mails.sort(key=lambda m: m.get("sent_at", ""), reverse=True)

    start = body.get("start", 0)
    limit = body.get("limit", 100)
    page = mails[start: start + limit]

    items = [_msg_to_demo_mail(m, read_flags) for m in page]
    return JSONResponse({"code": "S_OK", "var": items})


def _handle_read_message(body: dict[str, Any], username: str, email: str) -> JSONResponse:
    mail_id = body.get("id", "")
    mail = _find_mail_for_user(mail_id, email)
    if not mail:
        return JSONResponse({"code": "FA_ITEM_NOT_FOUND"})

    _mark_read(username, mail_id)

    ts = _sent_at_to_ms(mail.get("sent_at", ""))
    attachments: list[dict[str, Any]] = []
    if mail.get("attachment_name"):
        attachments.append(
            {
                "partId": mail.get("id") + "_att1",
                "name": mail.get("attachment_name"),
                "size": 0,
                "mimeType": "application/octet-stream",
            }
        )

    read_flags = _read_flags_for(username)
    folder = mail.get("folder") or "inbox"
    if folder == "sent":
        is_read = True
    elif mail_id in read_flags:
        is_read = read_flags[mail_id]
    else:
        is_read = folder != "inbox"

    var = {
        "id": mail_id,
        "subject": mail.get("subject", ""),
        "from": mail.get("from_addr", ""),
        "to": mail.get("to_addr", ""),
        "sender": mail.get("from_addr", ""),
        "sentDate": ts,
        "receivedDate": ts,
        "size": len(mail.get("body", "") or ""),
        "priority": 0,
        "flags": {
            "attached": bool(mail.get("attachment_name")),
            "read": is_read,
            "flagged": False,
        },
        "body": {
            "html": (mail.get("body") or "").replace("\n", "<br>"),
            "text": mail.get("body") or "",
        },
        "attachments": attachments,
    }
    return JSONResponse({"code": "S_OK", "var": var})


def _handle_get_message_data(body: dict[str, Any], username: str, email: str):
    mail_id = body.get("id", "")
    mail = _find_mail_for_user(mail_id, email)
    if not mail:
        return JSONResponse({"code": "FA_ITEM_NOT_FOUND"})

    if not mail.get("attachment_path"):
        return JSONResponse({"code": "FA_ITEM_NOT_FOUND"})

    path = _resolve_attachment(mail)
    if path is None:
        return JSONResponse({"code": "FA_ITEM_NOT_FOUND"})

    data = path.read_bytes()
    return Response(content=data, media_type="application/octet-stream")


@app.post("/coremail/s/json")
async def coremail_json_api(
    request: Request,
    sid: str = Query(...),
    func: str = Query(...),
):
    session = _sid_store.get(sid)
    if not session:
        return JSONResponse({"code": "FA_INVALID_SESSION"})

    username = session["username"]
    email = session["email"]

    try:
        body = await request.json()
    except Exception:
        body = {}

    if func == "mbox:listMessages":
        return _handle_list_messages(body, username, email)
    if func == "mbox:searchMessages":
        return _handle_search_messages(body, username, email)
    if func == "mbox:readMessage":
        return _handle_read_message(body, username, email)
    if func == "mbox:getMessageData":
        return _handle_get_message_data(body, username, email)

    return JSONResponse({"code": "FA_UNKNOWN_FUNC"})


if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="0.0.0.0", port=int(os.environ.get("WEBMAIL_PORT", "18081")))