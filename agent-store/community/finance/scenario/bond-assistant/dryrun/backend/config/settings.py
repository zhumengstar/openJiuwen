"""
债券报价助手 - 配置文件
部署相关项均从项目根目录 .env 读取（copy .env.example → .env）。
"""

import os
from pathlib import Path


def _load_project_env():
    try:
        from dotenv import load_dotenv
    except ImportError:
        return
    root = Path(__file__).resolve().parents[2]
    load_dotenv(root / ".env", override=False)


_load_project_env()


def _env(name, default=None):
    val = os.environ.get(name)
    if val is not None and str(val).strip():
        return str(val).strip()
    return default


def _env_bool(name, default=True):
    raw = _env(name)
    if raw is None:
        return default
    return raw.lower() not in ("0", "false", "no", "off")


def _env_int(name, default):
    raw = _env(name)
    if raw is None:
        return default
    try:
        return int(raw)
    except (TypeError, ValueError):
        return default


# ==================== 服务端口 ====================
PORT_BACKEND = _env_int("PORT_BACKEND", _env_int("FLASK_PORT", 8511))
PORT_NGINX = _env_int("PORT_NGINX", 8510)
FLASK_HOST = _env("FLASK_HOST", "0.0.0.0")

FLASK_CONFIG = {
    "host": FLASK_HOST,
    "port": PORT_BACKEND,
    "debug": _env_bool("FLASK_DEBUG", True),
    "use_reloader": False,
}

CORS_CONFIG = {
    "resources": {r"/api/*": {"origins": "*"}},
    "supports_credentials": True,
    "allow_headers": ["Content-Type", "Authorization", "Accept", "X-Requested-With"],
    "expose_headers": ["X-Server-Process-Ms", "X-Server-Get-Ms"],
    "methods": ["GET", "POST", "PUT", "DELETE", "OPTIONS"],
}

GUNICORN_CONFIG = {
    "bind": "%s:%d" % (_env("GUNICORN_BIND_HOST", "0.0.0.0"), PORT_BACKEND),
    "workers": _env_int("GUNICORN_WORKERS", 4),
    "worker_class": "gthread",
    "threads": _env_int("GUNICORN_THREADS", 2),
    "worker_connections": 1000,
    "timeout": _env_int("GUNICORN_TIMEOUT", 3600),
    "keepalive": 5,
    "max_requests": 1000,
    "max_requests_jitter": 50,
    "accesslog": "-",
    "errorlog": "-",
    "loglevel": "info",
    "proc_name": "bond_assistant_backend",
    "preload_app": True,
    "daemon": False,
}

# ==================== MySQL（全部从 .env 读取，无代码内默认值） ====================
DB_CONFIG = {
    "host": _env("DB_HOST"),
    "port": _env_int("DB_PORT", None),
    "user": _env("DB_USER"),
    "password": _env("DB_PASSWORD"),
    "database": _env("DB_NAME"),
    "charset": _env("DB_CHARSET"),
}

# ==================== 登录 / Session ====================
AUTH_LOGIN_USER = _env("APP_LOGIN_USER", "demo_user")
AUTH_LOGIN_PASSWORD = _env("APP_LOGIN_PASSWORD", "__YOUR_PASSWORD__")
FLASK_SECRET_KEY = _env("FLASK_SECRET_KEY", "__YOUR_SECRET_KEY__")

# ==================== 语料解析（BOND_QUOTE_API_* / Agent 编排） ====================
BOND_PARSE_UPSTREAM = _env("BOND_PARSE_UPSTREAM", "")
BOND_PARSE_HOST = _env("BOND_PARSE_HOST", "")
BOND_PARSE_PORT = _env("BOND_PARSE_PORT", "")
BOND_PARSE_SCHEME = _env("BOND_PARSE_SCHEME", "http")
BOND_PARSE_API_KEY = _env("BOND_PARSE_API_KEY", "")
BOND_PARSE_TIMEOUT = _env_int("BOND_PARSE_TIMEOUT", 0) or None

# 解析 HTTP 超时兜底（优先 BOND_PARSE_TIMEOUT）
BOND_QUOTE_LLM_TIMEOUT = _env_int("BOND_QUOTE_LLM_TIMEOUT", 600)
BOND_QUOTE_PARSE_VERBOSE_LOG = _env_bool("BOND_QUOTE_PARSE_VERBOSE_LOG", True)

# ==================== 外部 Agent Skills API（/api/v1/parse） ====================
BOND_PARSE_SKILLS_API_KEY = _env("BOND_PARSE_SKILLS_API_KEY") or None

# ==================== Agent 对话反代（前端同源 /api/v1/chat） ====================
BOND_AGENT_HOST = _env("BOND_AGENT_HOST", "127.0.0.1")
try:
    BOND_AGENT_PORT = int(_env("BOND_AGENT_PORT", "8090") or 8090)
except (TypeError, ValueError):
    BOND_AGENT_PORT = 8090
BOND_AGENT_SCHEME = (_env("BOND_AGENT_SCHEME") or "https").strip() or "https"
BOND_AGENT_UPSTREAM = (_env("BOND_AGENT_UPSTREAM") or "").strip() or (
    "%s://%s:%s"
    % (
        BOND_AGENT_SCHEME,
        BOND_AGENT_HOST if BOND_AGENT_HOST not in ("0.0.0.0", "") else "127.0.0.1",
        BOND_AGENT_PORT,
    )
)


def bond_parse_skills_api_key():
    """Skills 调用解析 API 的密钥；None 表示未配置（开发环境放行并返回 X-Auth-Warning）。"""
    key = (BOND_PARSE_SKILLS_API_KEY or "").strip()
    return key or None
