"""
债券报价助手 - 后端服务
"""

import logging
import os
import sys
import time
import urllib.parse
from datetime import datetime, timezone

from flask import Flask, Response, jsonify, request, send_from_directory, session
from flask_cors import CORS
from flask_wtf import CSRFProtect

from backend.config import (
    AUTH_LOGIN_PASSWORD,
    AUTH_LOGIN_USER,
    CORS_CONFIG,
    DB_CONFIG,
    FLASK_CONFIG,
    FLASK_SECRET_KEY,
)

logger = logging.getLogger(__name__)

# 确保 Python 路径
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
if BASE_DIR not in sys.path:
    sys.path.append(BASE_DIR)
ROOT_DIR = os.path.dirname(BASE_DIR)
FRONTEND_DIR = os.path.join(ROOT_DIR, "frontend")

# ==================== Flask / CORS / CSRF ====================
app = Flask(__name__)
app.secret_key = FLASK_SECRET_KEY
app.config["SESSION_COOKIE_HTTPONLY"] = True
app.config["SESSION_COOKIE_SAMESITE"] = "Lax"
CORS(app, **CORS_CONFIG)

# CSRF 防护：全局启用；/api/* 多为无状态 JSON（见文件末尾豁免），CSRFProtect 仍生效。
csrf = CSRFProtect(app)

_AUTH_PUBLIC_PREFIXES = (
    "/api/auth/",
    "/api/health",
    "/api/ping",
    "/api/v1/parse/schema",
    "/api/v1/parse/template.csv",
    "/api/v1/parse/templates",
)

# 注册债券报价助手 API 路由
try:
    from systems.bond_quote.api import register_bond_quote_routes
except ImportError:
    from backend.systems.bond_quote.api import register_bond_quote_routes
register_bond_quote_routes(app)

try:
    from systems.bond_quote.api_v1_parse import register_v1_parse_routes
except ImportError:
    from backend.systems.bond_quote.api_v1_parse import register_v1_parse_routes
register_v1_parse_routes(app)

# ==================== 日志 ====================
LOG_DIR = os.path.join(BASE_DIR, "log")
os.makedirs(LOG_DIR, exist_ok=True)
BACKEND_LOG_FILE = os.path.join(LOG_DIR, "backend.log")

_logger = logging.getLogger("bond_quote")
if not _logger.handlers:
    _handler = logging.FileHandler(BACKEND_LOG_FILE, encoding="utf-8")
    _handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(message)s", datefmt="%Y-%m-%d %H:%M:%S"))
    _logger.addHandler(_handler)
    _logger.setLevel(logging.INFO)


def _log_info(msg, user="-"):
    _logger.info("[%s] %s", user, msg)


def _log_warn(msg, user="-"):
    _logger.warning("[%s] %s", user, msg)


def _log_err(msg, user="-"):
    _logger.error("[%s] %s", user, msg)


# ==================== 请求日志 ====================
@app.before_request
def _before_request_log():
    from flask import g

    g.req_start = time.time()


@app.before_request
def _require_api_login():
    """债券业务 API 需先登录（OPTIONS 与 /api/auth、健康检查除外）。"""
    if request.method == "OPTIONS":
        return None
    path = request.path or ""
    if not path.startswith("/api/"):
        return None
    if any(path.startswith(p) for p in _AUTH_PUBLIC_PREFIXES):
        return None
    if path.startswith("/api/v1/parse/"):
        return None
    if path.startswith("/api/bond/") and not session.get("bond_logged_in"):
        return jsonify({"code": 401, "message": "未登录或会话已过期"}), 401
    return None


@app.after_request
def _after_request_log(response):
    try:
        from flask import g

        elapsed = (time.time() - getattr(g, "req_start", time.time())) * 1000
        path = request.path
        method = request.method
        status = response.status_code
        if path.startswith("/api/"):
            _log_info("%s %s | status=%d | %dms" % (method, path, status, int(elapsed)))
    except Exception as _exc:
        logger.debug("ignored: %s", _exc)
    return response


# ==================== API 接口 ====================


@app.route("/")
def index():
    """首页：本地开发直接打开登录页；无 frontend 时返回 JSON。"""
    login_html = os.path.join(FRONTEND_DIR, "login.html")
    if os.path.isfile(login_html):
        return send_from_directory(FRONTEND_DIR, "login.html")
    return jsonify(
        {
            "message": "债券报价助手后端服务",
            "version": "1.0.0",
            "status": "running",
            "endpoints": {
                "health": "/api/health",
                "rooms": "/api/bond/rooms",
            },
        }
    )


@app.route("/<path:filename>")
def frontend_static(filename):
    """托管 frontend/ 静态资源（无 Nginx 时本地可直接访问页面）。"""
    # 绝不能吞掉 /api/*：否则未匹配到的 API 会误报「接口不存在」且难排查
    if filename == "api" or filename.startswith("api/"):
        return jsonify({"code": 404, "message": "接口不存在"}), 404
    target = os.path.normpath(os.path.join(FRONTEND_DIR, filename))
    norm_front = os.path.normpath(FRONTEND_DIR)
    front_prefix = os.path.join(norm_front, "")
    if not target.startswith(front_prefix) and target != norm_front:
        return jsonify({"code": 404, "message": "页面不存在"}), 404
    if os.path.isfile(target):
        return send_from_directory(FRONTEND_DIR, filename)
    return jsonify({"code": 404, "message": "页面不存在"}), 404


@app.route("/api/auth/login", methods=["POST", "OPTIONS"])
def auth_login():
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    data = request.get_json(silent=True) or {}
    username = (data.get("username") or "").strip()
    password = data.get("password") or ""
    # 拒绝未替换的占位口令，避免演示默认凭据被误用
    _placeholder_marks = ("__YOUR_", "changeme", "CHANGE_ME", "placeholder")
    if any(m.lower() in (AUTH_LOGIN_PASSWORD or "").lower() for m in _placeholder_marks):
        return jsonify(
            {
                "code": 503,
                "message": "未配置有效登录口令：请复制 dryrun/.env.example 为 .env 并设置 APP_LOGIN_PASSWORD",
            }
        ), 503
    if (FLASK_SECRET_KEY or "").startswith("__YOUR_") or FLASK_SECRET_KEY in ("", "secret", "changeme"):
        return jsonify(
            {
                "code": 503,
                "message": "未配置有效 FLASK_SECRET_KEY：请在 dryrun/.env 中设置非占位密钥",
            }
        ), 503
    if username == AUTH_LOGIN_USER and password == AUTH_LOGIN_PASSWORD:
        session["bond_logged_in"] = True
        session["bond_username"] = username
        session.permanent = True
        return jsonify({"code": 200, "message": "登录成功", "data": {"username": username}})
    return jsonify({"code": 401, "message": "用户名或密码错误"}), 401


@app.route("/api/auth/logout", methods=["POST", "OPTIONS"])
def auth_logout():
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    session.pop("bond_logged_in", None)
    session.pop("bond_username", None)
    return jsonify({"code": 200, "message": "已退出"})


@app.route("/api/auth/session", methods=["GET", "OPTIONS"])
def auth_session():
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    logged_in = bool(session.get("bond_logged_in"))
    return jsonify(
        {
            "code": 200,
            "data": {
                "logged_in": logged_in,
                "username": session.get("bond_username") if logged_in else None,
            },
        }
    )


def _agent_upstream_base():
    try:
        from backend.config.settings import BOND_AGENT_UPSTREAM
    except ImportError:
        from config.settings import BOND_AGENT_UPSTREAM
    return (BOND_AGENT_UPSTREAM or "").rstrip("/")


def _require_login():
    if not session.get("bond_logged_in"):
        return jsonify({"code": 401, "message": "未登录或会话已过期"}), 401
    return None


def _session_owner():
    return (session.get("bond_username") or AUTH_LOGIN_USER or "demo_user").strip() or "demo_user"


@app.route("/api/v1/chat/stream", methods=["POST", "OPTIONS"])
def proxy_agent_chat_stream():
    """同源反代 Agent SSE，避免前端跨域直连 8090。需登录。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _require_login()
    if denied:
        return denied
    upstream = _agent_upstream_base()
    if not upstream:
        return jsonify({"code": 503, "message": "未配置 BOND_AGENT_UPSTREAM"}), 503
    payload = request.get_json(silent=True) or {}
    if not isinstance(payload, dict):
        payload = {}
    payload = dict(payload)
    payload["owner"] = _session_owner()
    import requests as _requests

    try:
        upstream_resp = _requests.post(
            urllib.parse.urljoin(f"{upstream.rstrip('/')}/", "api/v1/chat/stream"),
            json=payload,
            stream=True,
            timeout=(10, 600),
            headers={"Accept": "text/event-stream", "Content-Type": "application/json"},
        )
    except _requests.exceptions.RequestException as ex:
        return jsonify(
            {
                "code": 503,
                "message": "无法连接 Agent 服务（%s）：%s" % (upstream, str(ex)[:200]),
            }
        ), 503

    if upstream_resp.status_code >= 400:
        body = upstream_resp.text[:500]
        upstream_resp.close()
        return jsonify(
            {
                "code": upstream_resp.status_code,
                "message": "Agent 返回错误：" + body,
            }
        ), upstream_resp.status_code

    def _generate():
        try:
            for chunk in upstream_resp.iter_content(chunk_size=1024):
                if chunk:
                    yield chunk
        finally:
            upstream_resp.close()

    return Response(
        _generate(),
        status=200,
        mimetype="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )


@app.route("/api/v1/chat/sessions", methods=["GET", "POST", "OPTIONS"])
def proxy_agent_sessions():
    """会话列表 / 新建（反代 Agent，注入登录用户）。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _require_login()
    if denied:
        return denied
    upstream = _agent_upstream_base()
    if not upstream:
        return jsonify({"code": 503, "message": "未配置 BOND_AGENT_UPSTREAM"}), 503
    import requests as _requests

    owner = _session_owner()
    try:
        if request.method == "GET":
            limit = request.args.get("limit", "100")
            r = _requests.get(
                urllib.parse.urljoin(f"{upstream.rstrip('/')}/", "api/v1/chat/sessions"),
                params={"owner": owner, "limit": limit},
                timeout=30,
            )
        else:
            body = request.get_json(silent=True) or {}
            if not isinstance(body, dict):
                body = {}
            body = dict(body)
            body["owner"] = owner
            r = _requests.post(
                urllib.parse.urljoin(f"{upstream.rstrip('/')}/", "api/v1/chat/sessions"),
                json=body,
                timeout=30,
            )
    except _requests.exceptions.RequestException as ex:
        return jsonify(
            {
                "code": 503,
                "message": "无法连接 Agent 服务（%s）：%s" % (upstream, str(ex)[:200]),
            }
        ), 503
    try:
        data = r.json()
    except Exception:
        data = {"ok": False, "detail": r.text[:500]}
    return jsonify(data), r.status_code


@app.route("/api/v1/chat/sessions/<conv_id>", methods=["PATCH", "DELETE", "OPTIONS"])
def proxy_agent_session_item(conv_id):
    """重命名 / 删除会话。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _require_login()
    if denied:
        return denied
    upstream = _agent_upstream_base()
    if not upstream:
        return jsonify({"code": 503, "message": "未配置 BOND_AGENT_UPSTREAM"}), 503
    import requests as _requests

    owner = _session_owner()
    try:
        if request.method == "PATCH":
            body = request.get_json(silent=True) or {}
            if not isinstance(body, dict):
                body = {}
            body = dict(body)
            body["owner"] = owner
            r = _requests.patch(
                urllib.parse.urljoin(f"{upstream.rstrip('/')}/", f"api/v1/chat/sessions/{conv_id}"),
                json=body,
                timeout=30,
            )
        else:
            r = _requests.delete(
                urllib.parse.urljoin(f"{upstream.rstrip('/')}/", f"api/v1/chat/sessions/{conv_id}"),
                params={"owner": owner},
                timeout=60,
            )
    except _requests.exceptions.RequestException as ex:
        return jsonify(
            {
                "code": 503,
                "message": "无法连接 Agent 服务（%s）：%s" % (upstream, str(ex)[:200]),
            }
        ), 503
    try:
        data = r.json()
    except Exception:
        data = {"ok": False, "detail": r.text[:500]}
    return jsonify(data), r.status_code


@app.route("/api/v1/chat/sessions/<conv_id>/messages", methods=["GET", "OPTIONS"])
def proxy_agent_session_messages(conv_id):
    """拉取会话历史消息（UI 回放）。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _require_login()
    if denied:
        return denied
    upstream = _agent_upstream_base()
    if not upstream:
        return jsonify({"code": 503, "message": "未配置 BOND_AGENT_UPSTREAM"}), 503
    import requests as _requests

    owner = _session_owner()
    try:
        r = _requests.get(
            urllib.parse.urljoin(f"{upstream.rstrip('/')}/", f"api/v1/chat/sessions/{conv_id}/messages"),
            params={"owner": owner, "limit": request.args.get("limit", "500")},
            timeout=30,
        )
    except _requests.exceptions.RequestException as ex:
        return jsonify(
            {
                "code": 503,
                "message": "无法连接 Agent 服务（%s）：%s" % (upstream, str(ex)[:200]),
            }
        ), 503
    try:
        data = r.json()
    except Exception:
        data = {"ok": False, "detail": r.text[:500]}
    return jsonify(data), r.status_code


@app.route("/api/ping", methods=["GET", "OPTIONS"])
def ping():
    """仅用于确认进程能响应"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    return jsonify({"status": "pong"}), 200


@app.route("/api/health", methods=["GET", "OPTIONS"])
def health_check():
    """健康检查"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200

    # 检查数据库连接
    try:
        from backend.api import database_api

        conn = database_api.get_connection()
        db_status = "connected" if conn else "disconnected"
        if conn:
            try:
                conn.close()
            except Exception as _exc:
                logger.debug("ignored: %s", _exc)
    except Exception:
        db_status = "disconnected"

    maas_status = {"configured": False}
    try:
        from backend.systems.bond_quote.bond_llm_config import bond_maas_status

        maas_status = bond_maas_status()
    except Exception as ex:
        maas_status = {"configured": False, "error": str(ex)[:200]}

    return jsonify(
        {
            "status": "healthy",
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "database": db_status,
            "bond_quote_maas": maas_status,
        }
    )


# ==================== 错误处理 ====================


@app.errorhandler(404)
def not_found(error):
    return jsonify({"code": 404, "message": "接口不存在"}), 404


@app.errorhandler(500)
def internal_error(error):
    return jsonify({"code": 500, "message": "服务器内部错误"}), 500


def _exempt_stateless_api_csrf():
    """CSRFProtect 已全局启用；对 /api 无状态 JSON 端点豁免默认表单校验。"""
    for _rule in app.url_map.iter_rules():
        if _rule.rule.startswith("/api"):
            _view = app.view_functions.get(_rule.endpoint)
            if _view is not None:
                csrf.exempt(_view)


_exempt_stateless_api_csrf()


# ==================== 启动服务 ====================

if __name__ == "__main__":
    _log_info("债券报价助手后端服务启动")
    _log_info("数据库: %s:%s/%s" % (DB_CONFIG["host"], DB_CONFIG["port"], DB_CONFIG["database"]))
    app.run(**FLASK_CONFIG)
