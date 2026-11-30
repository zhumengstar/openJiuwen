"""量化因子挖掘 dryrun 配置（从 dryrun 根目录 .env 加载）。"""

from __future__ import annotations

import os
from pathlib import Path

_ROOT = Path(__file__).resolve().parents[1]
_env_file = _ROOT / ".env"
if _env_file.is_file():
    try:
        from dotenv import load_dotenv

        load_dotenv(_env_file, override=False)
    except ImportError:
        for line in _env_file.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            os.environ.setdefault(k.strip(), v.strip())

_BACKEND_DIR = Path(__file__).resolve().parent

FACTOR_FLASK_HOST = os.getenv("FACTOR_FLASK_HOST", "0.0.0.0")
FACTOR_FLASK_PORT = int(os.getenv("FACTOR_FLASK_PORT", "8520"))

TUSHARE_TOKEN = os.getenv("TUSHARE_TOKEN", "").strip()

FACTOR_MAAS_API_URL = (os.getenv("FACTOR_MAAS_API_URL") or "").strip()
FACTOR_MAAS_API_KEY = os.getenv("FACTOR_MAAS_API_KEY", "").strip()
FACTOR_MAAS_MODEL_ID = (os.getenv("FACTOR_MAAS_MODEL_ID") or "").strip()
FACTOR_MAAS_TIMEOUT = int(os.getenv("FACTOR_MAAS_TIMEOUT", "200"))

FACTOR_STORAGE_MODE = (os.getenv("FACTOR_STORAGE_MODE") or "json").strip().lower()
FACTOR_DEMO_MODE = (os.getenv("FACTOR_DEMO_MODE") or "").strip() in ("1", "true", "yes")

DB_HOST = os.getenv("DB_HOST", "127.0.0.1")
DB_PORT = int(os.getenv("DB_PORT", "3306"))
DB_USER = os.getenv("DB_USER", "root")
DB_PASSWORD = os.getenv("DB_PASSWORD", "")
globals()["DB_NAME"] = os.getenv("DB_NAME", "__YOUR_DB_NAME__")

_DATA_DIR_RAW = os.getenv("DATA_DIR", "backend/data")
DATA_DIR = str(_DATA_DIR_RAW if os.path.isabs(_DATA_DIR_RAW) else (_ROOT / _DATA_DIR_RAW))
