"""AI 原生对公信贷系统演示后端（Flask）。

为 dryrun 前端提供对公授信全链路 REST API：

  - GET  /api/health              健康检查
  - GET  /api/companies           模拟企业列表
  - POST /api/apply               发起授信申请（后台线程执行多智能体链路）
  - GET  /api/progress/<job_id>   查询执行进度
  - GET  /api/result/<job_id>     查询最终结果（报告 + 溯源）
  - POST /api/review/<job_id>     提交人工复核决策，继续完成放款 / 拒绝
  - GET  /                        前端首页

运行:
    cd corporate-credit-demo/dryrun
    python backend/app.py

⚠️ 本服务仅用于提示词/信贷流程演示与学习研究，示例企业为脱敏模拟数据，
不包含真实客户资产或敏感信息。
"""

import logging
import os
import sys
import threading
import uuid

from flask import Flask, jsonify, request, send_file
from flask_cors import CORS

from config import FLASK_DEBUG, FLASK_HOST, FLASK_PORT, LOG_LEVEL, PROJECT_ROOT

if PROJECT_ROOT not in sys.path:
    sys.path.append(PROJECT_ROOT)

from agent import engine, tools  # noqa: E402

# 使用具名 logger，避免修改根 logger 的全局副作用
logger = logging.getLogger("corporate-credit-web")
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

app = Flask(
    __name__,
    static_folder=os.path.join(os.path.dirname(__file__), "..", "frontend"),
    static_url_path="/static",
)
app.config["JSON_AS_ASCII"] = False
CORS(app)

# ---------------------------------------------------------------------------
# 内存 job store（单用户演示环境，不落盘；生产应替换为持久化存储）
# ---------------------------------------------------------------------------
_jobs = {}
_jobs_lock = threading.Lock()

_REVIEW_DECISIONS = ("approved", "approved_with_condition", "rejected")


def _update_job(job_id, **kwargs):
    with _jobs_lock:
        job = _jobs.get(job_id)
        if job is not None:
            job.update(kwargs)


def _run_job(job_id, company_name, loan_amount, loan_purpose, loan_term_months):
    """后台线程：执行多智能体授信全链路。"""

    def progress_cb(percent, stage, message):
        _update_job(job_id, percent=percent, stage=stage, message=message)

    try:
        state = engine.run_credit_application(
            company_name,
            loan_amount,
            loan_purpose,
            progress_cb=progress_cb,
            loan_term_months=loan_term_months,
        )
        with _jobs_lock:
            job = _jobs[job_id]
            job["state"] = state
            job["stage"] = state.stage
            job["percent"] = state.percent
            job["message"] = state.message
            if state.status == "pending_risk_review":
                job["status"] = "pending_risk_review"
            else:
                job["status"] = "done"
                job["report"] = engine.build_report(state)
        logger.info("授信处理完成：%s（status=%s）", job_id, _jobs[job_id]["status"])
    except Exception as exc:  # noqa: BLE001
        logger.exception("授信处理失败：%s", job_id)
        _update_job(job_id, status="error", message=f"处理失败：{exc}", error=str(exc))


# ---------------------------------------------------------------------------
# 路由
# ---------------------------------------------------------------------------
@app.route("/")
def index():
    index_path = os.path.join(app.static_folder, "index.html")
    if os.path.exists(index_path):
        return send_file(index_path)
    return "<h3>corporate-credit-demo 前端未找到，请检查 dryrun/frontend/</h3>", 404


@app.route("/wiki")
def wiki():
    wiki_path = os.path.join(app.static_folder, "wiki.html")
    if os.path.exists(wiki_path):
        return send_file(wiki_path)
    return "<h3>wiki 说明页未找到，请检查 dryrun/frontend/wiki.html</h3>", 404


@app.errorhandler(404)
def not_found(_err):
    return jsonify({"success": False, "error": "接口不存在"}), 404


@app.errorhandler(500)
def internal_error(_err):
    return jsonify({"success": False, "error": "服务内部错误"}), 500


@app.route("/api/health", methods=["GET"])
def health():
    return jsonify(
        {"success": True, "service": "corporate-credit-demo", "status": "ok"}
    )


@app.route("/api/companies", methods=["GET"])
def companies():
    try:
        items = [
            {
                "name": c["name"],
                "industry": c["industry"],
                "region": c["region"],
                "risk_level": c["risk_level"],
            }
            for c in tools.load_companies()
        ]
    except Exception as exc:  # noqa: BLE001
        return jsonify({"success": False, "error": f"加载企业失败：{exc}"}), 500
    return jsonify({"success": True, "companies": items})


@app.route("/api/apply", methods=["POST"])
def apply():
    body = request.get_json(silent=True) or {}
    company_name = (body.get("company_name") or "").strip()
    loan_purpose = (body.get("loan_purpose") or "").strip()
    raw_amount = body.get("loan_amount")
    try:
        loan_amount = float(raw_amount)
    except (TypeError, ValueError):
        loan_amount = 0.0

    raw_term = body.get("loan_term_months") or 12
    try:
        loan_term_months = int(raw_term)
    except (TypeError, ValueError):
        loan_term_months = 12

    if not company_name or not loan_purpose or loan_amount <= 0:
        return jsonify(
            {"success": False, "error": "请填写企业名称、贷款金额（万元）和贷款用途"}
        ), 400

    # 在创建任务前完成入参校验，避免非法申请先建单再变成 error 任务
    try:
        engine.validate_application(
            company_name, loan_amount, loan_purpose, loan_term_months
        )
    except ValueError as exc:
        return jsonify({"success": False, "error": str(exc)}), 400

    job_id = uuid.uuid4().hex[:12]
    job = {
        "id": job_id,
        "status": "running",
        "percent": 0,
        "stage": "初始化",
        "message": "任务已创建，等待执行",
        "company_name": company_name,
        "loan_amount": loan_amount,
        "loan_purpose": loan_purpose,
        "loan_term_months": loan_term_months,
        "state": None,
        "report": None,
        "error": None,
    }
    with _jobs_lock:
        _jobs[job_id] = job

    thread = threading.Thread(
        target=_run_job,
        args=(job_id, company_name, loan_amount, loan_purpose, loan_term_months),
        daemon=True,
    )
    thread.start()

    logger.info(
        "已启动授信申请：%s（%s，%.1f 万元，%d 个月）",
        job_id, company_name, loan_amount, loan_term_months,
    )
    return jsonify({"success": True, "job_id": job_id})


@app.route("/api/progress/<job_id>", methods=["GET"])
def progress(job_id):
    with _jobs_lock:
        job = _jobs.get(job_id)
    if job is None:
        return jsonify({"success": False, "error": "任务不存在"}), 404

    # 附带风险等级与信用评分，供前端人工复核面板展示
    risk_level = None
    score = None
    if job.get("state") is not None:
        state = job["state"]
        risk_level = state.risk_level
        score_obj = state.result.get("risk", {}).get("score_obj", {})
        score = score_obj.get("score")

    return jsonify(
        {
            "success": True,
            "status": job["status"],
            "percent": job["percent"],
            "stage": job["stage"],
            "message": job["message"],
            "error": job["error"],
            "needs_human_review": job["status"] in ("pending_risk_review", "pending_finance_review"),
            "risk_level": risk_level,
            "score": score,
        }
    )


@app.route("/api/result/<job_id>", methods=["GET"])
def result(job_id):
    with _jobs_lock:
        job = _jobs.get(job_id)
    if job is None:
        return jsonify({"success": False, "error": "任务不存在"}), 404
    if job["status"] != "done":
        return jsonify(
            {"success": False, "status": job["status"], "error": job["error"] or "任务尚未完成"}
        ), 409
    return jsonify({"success": True, "result": job["report"]})


@app.route("/api/review/<job_id>", methods=["POST"])
def review(job_id):
    """风控审批岗决策：通过 / 附条件后流转财务放款岗，拒绝则结束。"""
    body = request.get_json(silent=True) or {}
    decision = (body.get("decision") or "").strip()
    if decision not in _REVIEW_DECISIONS:
        return jsonify(
            {"success": False, "error": f"decision 仅支持 {'/'.join(_REVIEW_DECISIONS)}"}
        ), 400

    with _jobs_lock:
        job = _jobs.get(job_id)
        state = job["state"] if job else None
    if state is None or job["status"] != "pending_risk_review":
        return jsonify({"success": False, "error": "任务未处于待风控审批状态"}), 409

    try:
        engine.finalize_application(state, decision)
        with _jobs_lock:
            job["stage"] = state.stage
            job["percent"] = state.percent
            job["message"] = state.message
            if state.status == "pending_finance_review":
                job["status"] = "pending_finance_review"
            else:
                job["status"] = "done"
                job["report"] = engine.build_report(state)
    except Exception as exc:  # noqa: BLE001
        logger.exception("风控审批失败：%s", job_id)
        return jsonify({"success": False, "error": f"风控审批失败：{exc}"}), 500

    return jsonify({"success": True})


@app.route("/api/finance-review/<job_id>", methods=["POST"])
def finance_review(job_id):
    """财务放款岗核验决策：完成放款 / 暂缓拒放，随后导出报告。"""
    body = request.get_json(silent=True) or {}
    decision = (body.get("decision") or "").strip()
    if decision not in _REVIEW_DECISIONS:
        return jsonify(
            {"success": False, "error": f"decision 仅支持 {'/'.join(_REVIEW_DECISIONS)}"}
        ), 400

    with _jobs_lock:
        job = _jobs.get(job_id)
        state = job["state"] if job else None
    if state is None or job["status"] != "pending_finance_review":
        return jsonify({"success": False, "error": "任务未处于待财务核验状态"}), 409

    try:
        engine.finalize_finance(state, decision)
        report_obj = engine.build_report(state)
        with _jobs_lock:
            job["report"] = report_obj
            job["status"] = "done"
            job["stage"] = state.stage
            job["percent"] = state.percent
            job["message"] = state.message
    except Exception as exc:  # noqa: BLE001
        logger.exception("财务放款核验失败：%s", job_id)
        return jsonify({"success": False, "error": f"财务放款核验失败：{exc}"}), 500

    return jsonify({"success": True})


@app.route("/api/jobs", methods=["GET"])
def list_jobs():
    """全部授信任务概览（供智能体监控台选择业务）。"""
    with _jobs_lock:
        items = []
        for job in _jobs.values():
            state = job.get("state")
            items.append(
                {
                    "id": job["id"],
                    "company_name": job["company_name"],
                    "loan_amount": job["loan_amount"],
                    "loan_purpose": job["loan_purpose"],
                    "loan_term_months": job.get("loan_term_months"),
                    "status": job["status"],
                    "risk_level": state.risk_level if state else None,
                    "stage": job["stage"],
                    "message": job["message"],
                }
            )
    items.sort(key=lambda x: x["id"])
    return jsonify({"success": True, "jobs": items})


@app.route("/api/review-tasks", methods=["GET"])
def review_tasks():
    """风控审批工作台待办：处于人工复核状态的任务。"""
    with _jobs_lock:
        items = []
        for job in _jobs.values():
            if job["status"] != "pending_risk_review":
                continue
            state = job.get("state")
            score = None
            if state is not None:
                score = state.result.get("risk", {}).get("score_obj", {}).get("score")
            items.append(
                {
                    "id": job["id"],
                    "company_name": job["company_name"],
                    "loan_amount": job["loan_amount"],
                    "loan_purpose": job["loan_purpose"],
                    "risk_level": state.risk_level if state else None,
                    "score": score,
                    "stage": job["stage"],
                    "message": job["message"],
                }
            )
    return jsonify({"success": True, "tasks": items})


@app.route("/api/state/<job_id>", methods=["GET"])
def get_state(job_id):
    """返回任务完整状态（事件溯源 + 结构化结果），供监控台与决策溯源使用。"""
    with _jobs_lock:
        job = _jobs.get(job_id)
    if job is None:
        return jsonify({"success": False, "error": "任务不存在"}), 404
    state = job.get("state")
    return jsonify({"success": True, "state": state.to_dict() if state else None})


@app.route("/api/finance-tasks", methods=["GET"])
def finance_tasks():
    """财务工作台待办：待财务放款岗核验（已跑完转移定价与流动性）的任务。"""
    with _jobs_lock:
        items = []
        for job in _jobs.values():
            if job["status"] != "pending_finance_review":
                continue
            state = job.get("state")
            treasury = state.result.get("treasury", {}) if state else {}
            pricing = treasury.get("pricing", {})
            liquidity = treasury.get("liquidity", {})
            items.append(
                {
                    "id": job["id"],
                    "company_name": job["company_name"],
                    "loan_amount": job["loan_amount"],
                    "loan_term_months": job.get("loan_term_months"),
                    "risk_level": state.risk_level if state else None,
                    "transfer_price": pricing.get("transfer_price"),
                    "recommended_rate": pricing.get("recommended_rate"),
                    "liquidity_level": liquidity.get("level"),
                    "liquidity_score": liquidity.get("score"),
                    "stage": job["stage"],
                    "message": job["message"],
                }
            )
    items.sort(key=lambda x: x["id"])
    return jsonify({"success": True, "tasks": items})


if __name__ == "__main__":
    app.run(host=FLASK_HOST, port=FLASK_PORT, debug=FLASK_DEBUG)
