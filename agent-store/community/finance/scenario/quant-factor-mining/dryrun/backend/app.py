"""量化因子挖掘 dryrun Flask 服务（默认端口 8520）。"""

from __future__ import annotations

import os
import sys

from flask import Flask, jsonify, redirect, send_from_directory
from flask_cors import CORS
from flask_wtf import CSRFProtect

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
if BASE_DIR not in sys.path:
    sys.path.append(BASE_DIR)

ROOT_DIR = os.path.dirname(BASE_DIR)
FRONTEND_DIR = os.path.join(ROOT_DIR, "frontend")
COMMON_DIR = os.path.join(FRONTEND_DIR, "common")

try:
    from config import (
        FACTOR_DEMO_MODE,
        FACTOR_FLASK_HOST,
        FACTOR_FLASK_PORT,
        FACTOR_MAAS_API_KEY,
        FACTOR_MAAS_API_URL,
        FACTOR_STORAGE_MODE,
        TUSHARE_TOKEN,
    )
except ImportError:
    FACTOR_FLASK_HOST = os.getenv("FACTOR_FLASK_HOST", "0.0.0.0")
    FACTOR_FLASK_PORT = int(os.getenv("FACTOR_FLASK_PORT", "8520"))
    FACTOR_STORAGE_MODE = os.getenv("FACTOR_STORAGE_MODE", "json")
    TUSHARE_TOKEN = os.getenv("TUSHARE_TOKEN", "")
    FACTOR_MAAS_API_URL = os.getenv("FACTOR_MAAS_API_URL", "")
    FACTOR_MAAS_API_KEY = os.getenv("FACTOR_MAAS_API_KEY", "")
    FACTOR_DEMO_MODE = os.getenv("FACTOR_DEMO_MODE", "") in ("1", "true", "yes")

app = Flask(__name__)
app.config["SECRET_KEY"] = os.environ.get("FLASK_SECRET_KEY") or os.urandom(24)
CORS(app, resources={r"/api/*": {"origins": "*"}})

# CSRF 防护：全局启用；/api/* 无状态 JSON 端点在文件末尾豁免默认校验。
csrf = CSRFProtect(app)

try:
    from factor_mining import register_routes
except ImportError:
    from backend.factor_mining import register_routes

register_routes(app)


def _health_body():
    return {
        "status": "ok",
        "service": "quant-factor-mining",
        "storage": (FACTOR_STORAGE_MODE or "json").strip().lower(),
        "tushare_configured": bool((TUSHARE_TOKEN or "").strip()),
        "maas_configured": bool((FACTOR_MAAS_API_URL or "").strip() and (FACTOR_MAAS_API_KEY or "").strip()),
        "demo_mode_default": bool(FACTOR_DEMO_MODE),
    }


@app.route("/api/health", methods=["GET"])
def api_health():
    return jsonify(_health_body())


@app.route("/")
def root_index():
    index_path = os.path.join(FRONTEND_DIR, "index.html")
    if os.path.isfile(index_path):
        return redirect("/systems/factor-mining/index.html")
    return jsonify(_health_body())


@app.route("/systems/factor-mining/")
@app.route("/systems/factor-mining/<path:filename>")
def factor_mining_frontend(filename="index.html"):
    if filename == "" or filename.endswith("/"):
        filename = "index.html"
    target = os.path.normpath(os.path.join(FRONTEND_DIR, filename))
    safe_root = os.path.normpath(FRONTEND_DIR)
    if not target.startswith(safe_root + os.sep) and target != safe_root:
        return jsonify({"code": 404, "message": "页面不存在"}), 404
    if os.path.isfile(target):
        return send_from_directory(FRONTEND_DIR, filename)
    return jsonify({"code": 404, "message": "页面不存在"}), 404


@app.route("/common/<path:filename>")
def common_frontend(filename):
    target = os.path.normpath(os.path.join(COMMON_DIR, filename))
    safe_root = os.path.normpath(COMMON_DIR)
    if not target.startswith(safe_root + os.sep) and target != safe_root:
        return jsonify({"code": 404, "message": "资源不存在"}), 404
    if os.path.isfile(target):
        return send_from_directory(COMMON_DIR, filename)
    return jsonify({"code": 404, "message": "资源不存在"}), 404


def _exempt_stateless_api_csrf():
    """CSRFProtect 已全局启用；对 /api 无状态 JSON 端点豁免默认表单校验。"""
    for _rule in app.url_map.iter_rules():
        if _rule.rule.startswith("/api"):
            _view = app.view_functions.get(_rule.endpoint)
            if _view is not None:
                csrf.exempt(_view)


_exempt_stateless_api_csrf()


if __name__ == "__main__":
    app.run(host=FACTOR_FLASK_HOST, port=FACTOR_FLASK_PORT, debug=False)
