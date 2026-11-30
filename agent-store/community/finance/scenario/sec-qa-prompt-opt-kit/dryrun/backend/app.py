"""
证券 QA 提示词优化 Web 演示后端 (Flask)
========================================

为 dryrun 前端提供提示词优化的 REST API：

  - GET  /api/health             健康检查
  - GET  /api/datasets           可选 badcase 数据集列表
  - POST /api/optimize           启动一次提示词优化（后台线程 + 进度回调）
  - GET  /api/progress/<job_id>  查询执行进度
  - GET  /api/result/<job_id>    查询执行结果（优化后提示词 + 总结 + HTML 报告）
  - GET  /                       前端首页

运行:
    cd sec-qa-prompt-opt-kit/dryrun
    python backend/app.py

⚠️ 重要声明：本服务仅用于提示词优化演示与学习研究，示例 badcase 数据为演示合成数据，
不包含真实客户资产或敏感信息。
"""

import logging
import math
import os
import sys
import threading
import time
import uuid

from flask import Flask, jsonify, request, send_file
from flask_cors import CORS
from flask_wtf import CSRFProtect

# 允许直接 `python backend/app.py` 时正确导入 agent 引擎
_AGENT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "agent"))
if _AGENT_DIR not in sys.path:
    sys.path.append(_AGENT_DIR)

from config import (  # noqa: E402
    AGENT_DIR,
    DATASET_DIR,
    DEFAULT_DATASET,
    FLASK_DEBUG,
    FLASK_HOST,
    FLASK_PORT,
    LOG_LEVEL,
    OUTPUT_DIR,
)
import engine  # noqa: E402

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
logger = logging.getLogger("prompt-opt-web")
if not logger.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(
        logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
            "%Y-%m-%d %H:%M:%S",
        )
    )
    logger.addHandler(_handler)
logger.setLevel(getattr(logging, LOG_LEVEL.upper(), logging.INFO))
logger.propagate = False

# 无状态 JSON API（无 Cookie 会话，同源部署）
app = Flask(
    __name__,
    static_folder=os.path.join(os.path.dirname(__file__), "..", "frontend"),
    static_url_path="/static",
)
app.config["JSON_AS_ASCII"] = False
CORS(app)

# CSRF 防护：注册 Flask-WTF CSRFProtect（默认全局启用）。
# 本服务的 /api/* 为无 Cookie 会话的无状态 JSON API，浏览器不会自动携带会话
# Cookie，CSRF 无实际攻击面，故对 /api/* 数据端点豁免默认校验（见文件末尾）。
app.config["SECRET_KEY"] = os.environ.get("FLASK_SECRET_KEY") or os.urandom(24)
csrf = CSRFProtect(app)

# ---------------------------------------------------------------------------
# 内存 job store（单用户演示环境，不落盘）
# ---------------------------------------------------------------------------
_jobs = {}
_jobs_lock = threading.Lock()


def _new_job(prompt, mode, dataset):
    job_id = uuid.uuid4().hex[:12]
    job = {
        "id": job_id,
        "status": "pending",  # pending | running | done | error
        "percent": 0,
        "stage": "排队中",
        "message": "任务已创建，等待执行",
        "prompt": prompt,
        "mode": mode,
        "dataset": dataset,
        "created_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "error": None,
        "result": None,
    }
    with _jobs_lock:
        _jobs[job_id] = job
    return job_id


def _update_job(job_id, **kwargs):
    with _jobs_lock:
        job = _jobs.get(job_id)
        if job is not None:
            job.update(kwargs)


# ---------------------------------------------------------------------------
# JSON 序列化工具（NaN/Inf → None，避免前端 JSON.parse 报错）
# ---------------------------------------------------------------------------
def _sanitize(value):
    import numpy as np

    if value is None:
        return None
    if isinstance(value, bool):
        return value
    if isinstance(value, (int,)):
        return value
    if isinstance(value, float):
        if math.isnan(value) or math.isinf(value):
            return None
        return round(value, 6)
    if isinstance(value, (np.integer,)):
        return int(value)
    if isinstance(value, (np.floating,)):
        return _sanitize(float(value))
    if isinstance(value, str):
        return value
    if isinstance(value, (list, tuple)):
        return [_sanitize(v) for v in value]
    if isinstance(value, dict):
        return {str(k): _sanitize(v) for k, v in value.items()}
    return str(value)


def _jsonify_safe(data, status=200):
    return jsonify(_sanitize(data)), status


# ---------------------------------------------------------------------------
# 后台优化任务
# ---------------------------------------------------------------------------
def _run_job(job_id, prompt, mode, dataset):
    _update_job(job_id, status="running", percent=0, stage="初始化", message="开始提示词优化…")

    def progress_cb(percent, stage, message):
        _update_job(
            job_id,
            status="running",
            percent=percent,
            stage=stage,
            message=message,
        )

    try:
        report_data, optimization_summary, report_html = engine.run_optimization(
            prompt,
            mode=mode,
            progress_cb=progress_cb,
            dataset_path=dataset,
        )

        baseline_stats = report_data.get("baseline", {}).get("stats", {})
        final_block = report_data.get("final") or {}
        final_stats = final_block.get("stats", {})
        final_prompt = final_block.get("prompt", "")
        iterations = report_data.get("iterations", [])
        accepted_iteration = report_data.get("accepted_iteration")

        job_result = {
            "optimized_prompt": final_prompt,
            "optimization_summary": optimization_summary,
            "report_html": report_html,
            "baseline_stats": baseline_stats,
            "final_stats": final_stats,
            "threshold": report_data.get("threshold"),
            "max_iterations": report_data.get("max_iterations"),
            "accepted_iteration": accepted_iteration,
            "iteration_count": len(iterations),
            "generated_at": report_data.get("generated_at"),
        }
        _update_job(
            job_id,
            status="done",
            percent=100,
            stage="完成",
            message="优化完成",
            result=job_result,
        )
        logger.info("优化任务完成：%s（mode=%s, dataset=%s）", job_id, mode, dataset)
    except Exception as exc:  # noqa: BLE001
        logger.exception("优化任务失败：%s", job_id)
        _update_job(
            job_id,
            status="error",
            stage="失败",
            message=f"优化失败：{exc}",
            error=str(exc),
        )


# ---------------------------------------------------------------------------
# 路由
# ---------------------------------------------------------------------------
@app.route("/")
def index():
    index_path = os.path.join(app.static_folder, "index.html")
    if os.path.exists(index_path):
        return send_file(index_path)
    return "<h3>sec-qa-prompt-opt-kit 前端未找到，请检查 dryrun/frontend/</h3>", 404


@app.errorhandler(404)
def not_found(_err):
    return _jsonify_safe({"success": False, "error": "接口不存在"}, 404)


@app.errorhandler(500)
def internal_error(_err):
    return _jsonify_safe({"success": False, "error": "服务内部错误"}, 500)


@app.route("/api/health", methods=["GET"])
def health():
    return _jsonify_safe({"success": True, "service": "sec-qa-prompt-opt-kit", "status": "ok"})


@app.route("/api/datasets", methods=["GET"])
def datasets():
    items = []
    if os.path.isdir(DATASET_DIR):
        for name in sorted(os.listdir(DATASET_DIR)):
            if name.lower().endswith(".csv"):
                items.append({"name": name, "value": name})
    return _jsonify_safe(
        {
            "success": True,
            "default": os.path.basename(DEFAULT_DATASET),
            "datasets": items,
        }
    )


@app.route("/api/optimize", methods=["POST"])
def optimize():
    body = request.get_json(silent=True) or {}
    prompt = (body.get("prompt") or "").strip()
    mode = body.get("mode", "quick")
    dataset_name = (body.get("dataset") or "").strip()

    if not prompt:
        return _jsonify_safe({"success": False, "error": "请先填写或粘贴优化前提示词"}, 400)
    if mode not in ("quick", "deep"):
        return _jsonify_safe({"success": False, "error": "mode 仅支持 quick / deep"}, 400)

    # 数据集：仅允许 dataset 目录内的文件名，防止路径穿越
    if dataset_name:
        dataset = os.path.join(DATASET_DIR, os.path.basename(dataset_name))
        if not os.path.isfile(dataset):
            return _jsonify_safe({"success": False, "error": f"数据集不存在：{dataset_name}"}, 400)
    else:
        dataset = DEFAULT_DATASET

    if not os.path.isfile(dataset):
        return _jsonify_safe({"success": False, "error": f"默认数据集不存在：{dataset}"}, 400)

    job_id = _new_job(prompt, mode, os.path.basename(dataset))
    thread = threading.Thread(
        target=_run_job,
        args=(job_id, prompt, mode, dataset),
        daemon=True,
    )
    thread.start()

    logger.info("已启动优化任务：%s（mode=%s, dataset=%s）", job_id, mode, os.path.basename(dataset))
    return _jsonify_safe({"success": True, "job_id": job_id})


@app.route("/api/progress/<job_id>", methods=["GET"])
def progress(job_id):
    with _jobs_lock:
        job = _jobs.get(job_id)
    if job is None:
        return _jsonify_safe({"success": False, "error": "任务不存在"}, 404)
    return _jsonify_safe(
        {
            "success": True,
            "status": job["status"],
            "percent": job["percent"],
            "stage": job["stage"],
            "message": job["message"],
            "error": job["error"],
        }
    )


@app.route("/api/result/<job_id>", methods=["GET"])
def result(job_id):
    with _jobs_lock:
        job = _jobs.get(job_id)
    if job is None:
        return _jsonify_safe({"success": False, "error": "任务不存在"}, 404)
    if job["status"] != "done":
        return _jsonify_safe(
            {
                "success": False,
                "status": job["status"],
                "error": job["error"] or "任务尚未完成",
            },
            409,
        )
    payload = dict(job["result"])
    payload["success"] = True
    payload["mode"] = job["mode"]
    payload["dataset"] = job["dataset"]
    return _jsonify_safe(payload)


# ────────────────────────────────────────────────────────────────────────────
# CSRF 豁免：/api/* 为无 Cookie 会话的无状态 JSON API，CSRF 无实际攻击面
# ────────────────────────────────────────────────────────────────────────────
def _exempt_stateless_api_csrf():
    for _rule in app.url_map.iter_rules():
        if _rule.rule.startswith("/api"):
            _view = app.view_functions.get(_rule.endpoint)
            if _view is not None:
                csrf.exempt(_view)


_exempt_stateless_api_csrf()

if __name__ == "__main__":
    logger.info("sec-qa-prompt-opt-kit Web 演示后端启动：http://%s:%d", FLASK_HOST, FLASK_PORT)
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)