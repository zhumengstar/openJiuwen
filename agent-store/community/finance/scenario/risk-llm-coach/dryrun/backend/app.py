"""risk-llm-coach FastAPI 后端：客户语言交互 → 引擎路由与执行 → 结果展示。"""

import json
import logging
import math
import os
import sys

# 加入 coach 与 dryrun/config（追加到 sys.path 尾部，规避 G.PSL.03）
_DRYRUN_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
_AGENT_DIR = os.path.abspath(os.path.join(_DRYRUN_DIR, "..", "agent"))
for _p in (_DRYRUN_DIR, _AGENT_DIR):
    if _p not in sys.path:
        sys.path.append(_p)

from coach.coordinator import engine_help, handle_message  # noqa: E402
from coach.docreader import load_doc  # noqa: E402
from config import (  # noqa: E402
    AGENT_DIR,
    ARTIFACTS_DIR,
    FRONTEND_DIR,
    LOG_LEVEL,
)
from fastapi import FastAPI, HTTPException, Request  # noqa: E402
from fastapi.middleware.cors import CORSMiddleware  # noqa: E402
from fastapi.responses import FileResponse, Response  # noqa: E402

logger = logging.getLogger("app")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s"))
    logger.addHandler(_handler)
logger.setLevel(getattr(logging, LOG_LEVEL.upper(), logging.INFO))
logger.propagate = False

app = FastAPI(
    title="risk-llm-coach 风险智能交互编排 API",
    description="客户自然语言 → 规则/大模型路由到 6 个银行风控引擎 → 模拟计量与结果讲解。"
    "全部数据为模拟合成，仅供教学演示。",
    version="0.1.0",
)
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


def _sanitize(obj):
    """递归清洗 NaN/Inf → None，保证 JSON 序列化合法。"""
    if isinstance(obj, dict):
        return {k: _sanitize(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [_sanitize(v) for v in obj]
    if obj is None or isinstance(obj, (str, bool, int)):
        return obj
    if isinstance(obj, float):
        return None if math.isnan(obj) or math.isinf(obj) else obj
    if hasattr(obj, "item"):
        try:
            return _sanitize(obj.item())
        except Exception:  # noqa: BLE001
            pass
    return str(obj)


def _json(data, status: int = 200):
    return Response(
        content=json.dumps(_sanitize(data), ensure_ascii=False),
        status_code=status,
        media_type="application/json",
    )


@app.get("/")
def index():
    """前端聊天页面。"""
    page = os.path.join(FRONTEND_DIR, "index.html")
    if not os.path.exists(page):
        raise HTTPException(status_code=404, detail="前端页面未找到")
    return FileResponse(page, media_type="text/html")


_recent = {"intent": None, "result": None, "label": None}


@app.get("/api/health")
def health():
    return _json({"status": "ok", "service": "risk-llm-coach", "agent_dir_exists": os.path.isdir(AGENT_DIR)})


@app.get("/api/engines")
def engines():
    """可编排引擎能力清单。"""
    return _json({"success": True, "engines": engine_help()})


@app.get("/api/engine/{engine_id}/doc")
def engine_doc(engine_id: str, kind: str = "intro"):
    """引擎业务逻辑文档（intro=业务介绍 / algorithm=算法规格）。"""
    text = load_doc(engine_id, kind)
    if text is None:
        raise HTTPException(status_code=404, detail=f"引擎 {engine_id} 无 {kind} 文档")
    return _json({"success": True, "engine_id": engine_id, "kind": kind, "markdown": text})


@app.post("/api/chat")
async def chat(request: Request):
    """客户消息 → 路由 → 执行引擎 → 结果与讲解（同步；耗时取决于引擎）。"""
    try:
        body = await request.json()
    except Exception:  # noqa: BLE001
        body = {}
    message = (body.get("message") or "").strip()
    if not message:
        raise HTTPException(status_code=400, detail="message 不能为空")
    if len(message) > 4000:
        raise HTTPException(status_code=400, detail="message 过长（≤4000 字）")

    out = handle_message(message, artifacts_root=ARTIFACTS_DIR)
    if not out.get("help"):
        _recent.update(
            {"intent": out.get("intent"), "result": out.get("result"), "label": (out.get("intent") or {}).get("label")}
        )
    return _json({"success": True, **out})


@app.get("/api/artifact")
def artifact(path: str = "", download: int = 0):
    """受控读取引擎产物：PNG 内联展示；CSV/Markdown 可选下载（download=1）。"""
    ext = os.path.splitext(path)[1].lower()
    allowed = {".png": "image/png", ".csv": "text/csv", ".md": "text/markdown", ".json": "application/json"}
    if ext not in allowed:
        raise HTTPException(status_code=400, detail="仅支持 PNG/CSV/Markdown/JSON 产物")
    norm = os.path.normpath(path)
    if norm.startswith("..") or os.path.isabs(norm):
        raise HTTPException(status_code=400, detail="非法产物路径")
    full = os.path.abspath(os.path.join(ARTIFACTS_DIR, norm))
    if not full.startswith(os.path.abspath(ARTIFACTS_DIR)) or not os.path.exists(full):
        raise HTTPException(status_code=404, detail="产物不存在")
    if ext == ".png" and not download:
        return FileResponse(full, media_type=allowed[ext])
    return FileResponse(full, media_type=allowed[ext], filename=os.path.basename(full))


@app.post("/api/report")
async def smart_report(request: Request):
    """对最近一次计量结果生成智能分析报告。

    优先级：① 引擎自带 MAAS 分析（result.engine_report）→ ② risk-llm-coach
    大模型报告 → ③ 规则模板。可下载 Markdown。
    """
    if not _recent["result"]:
        raise HTTPException(status_code=400, detail="尚无计量结果，请先通过对话运行一个引擎")
    try:
        body = await request.json()
    except Exception:  # noqa: BLE001
        body = {}
    regenerate = bool(body.get("regenerate"))
    if regenerate or _recent.get("report") is None:
        _recent["report"] = _build_report()
    rep = _recent["report"]
    return _json({"success": True, **rep})


def _build_report() -> dict:
    """组装报告：优先引擎自带 MAAS 分析，否则 risk-llm-coach 报告。"""
    result = _recent["result"] or {}
    label = _recent["label"] or "风控引擎"
    engine_rep = result.get("engine_report")
    if engine_rep and engine_rep.get("source") == "engine-llm":
        return {
            "title": f"{label} · 智能分析报告（引擎口径）",
            "markdown": engine_rep.get("markdown", ""),
            "source": "engine-llm",
            "model": engine_rep.get("model"),
        }
    from coach.report import generate_report

    rep = generate_report(label, result)
    return {"title": rep.title, "markdown": rep.markdown, "source": rep.source, "model": rep.model}


if __name__ == "__main__":
    import uvicorn
    from config import API_HOST, API_PORT  # noqa: E402

    logger.info("risk-llm-coach 后端启动：接口 %s:%s", API_HOST, API_PORT)
    uvicorn.run(app, host=API_HOST, port=API_PORT, log_level=LOG_LEVEL.lower())
