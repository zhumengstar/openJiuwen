"""量化因子挖掘 HTTP 路由。"""

import copy
import importlib
import os
import time

from flask import Blueprint, jsonify, request

try:
    from common.app_support import _json_safe
except ImportError:
    from backend.common.app_support import _json_safe

try:
    from common.logger_util import error as _log_err
    from common.logger_util import info as _log_info
except ImportError:
    from backend.common.logger_util import error as _log_err
    from backend.common.logger_util import info as _log_info

try:
    from config import FACTOR_DEMO_MODE, FACTOR_MAAS_API_KEY, FACTOR_MAAS_API_URL, FACTOR_STORAGE_MODE, TUSHARE_TOKEN
except ImportError:
    FACTOR_STORAGE_MODE = os.getenv("FACTOR_STORAGE_MODE", "json")
    TUSHARE_TOKEN = os.getenv("TUSHARE_TOKEN", "")
    FACTOR_MAAS_API_URL = os.getenv("FACTOR_MAAS_API_URL", "")
    FACTOR_MAAS_API_KEY = os.getenv("FACTOR_MAAS_API_KEY", "")
    FACTOR_DEMO_MODE = os.getenv("FACTOR_DEMO_MODE", "") in ("1", "true", "yes")

factor_http_bp = Blueprint("factor_mining_http", __name__)


def _demo_write_allowed():
    """公开演示默认只读；须显式 FACTOR_ALLOW_DEMO_DB_WRITE=1 才允许写接口。"""
    return (os.getenv("FACTOR_ALLOW_DEMO_DB_WRITE") or os.getenv("BOND_ALLOW_DEMO_DB_WRITE") or "").strip() in (
        "1",
        "true",
        "TRUE",
        "yes",
    )


def _deny_unless_demo_write():
    if _demo_write_allowed():
        return None
    return jsonify(
        {
            "code": 403,
            "message": "拒绝写操作：请设置 FACTOR_ALLOW_DEMO_DB_WRITE=1，并确认仅用于本地 dryrun/演示。",
        }
    ), 403


def _import_runner(name):
    for mod_name in ("factor_mining.runner", "backend.factor_mining.runner"):
        try:
            mod = importlib.import_module(mod_name)
            return getattr(mod, name)
        except ImportError:
            continue
    mod = importlib.import_module("factor_mining.runner")
    return getattr(mod, name)


def _health_payload():
    return {
        "status": "ok",
        "storage": (FACTOR_STORAGE_MODE or "json").strip().lower(),
        "tushare_configured": bool((TUSHARE_TOKEN or "").strip()),
        "maas_configured": bool((FACTOR_MAAS_API_URL or "").strip() and (FACTOR_MAAS_API_KEY or "").strip()),
        "demo_mode_default": bool(FACTOR_DEMO_MODE),
    }


@factor_http_bp.route("/api/factor-mining/health", methods=["GET", "OPTIONS"])
def factor_health():
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    return jsonify(_health_payload())


@factor_http_bp.route("/api/factor-mining/validate-code", methods=["POST", "OPTIONS"])
def validate_code():
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        validate_factor_code = _import_runner("validate_factor_code")
        data = request.get_json(silent=True) or {}
        code = data.get("code") or ""
        result = validate_factor_code(code)
        if result.get("ok"):
            return jsonify({"ok": True, "error": None})
        return jsonify({"ok": False, "error": result.get("error") or "校验失败"}), 400
    except Exception as e:
        _log_err("[因子挖掘 validate-code] %s" % str(e)[:200])
        return jsonify({"ok": False, "error": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/run", methods=["POST", "OPTIONS"])
def factor_mining_run():
    """量化因子挖掘流水线入口。

    POST JSON: prompt / start_date / end_date / max_stocks / pool_id / backtest_mode / demo。
    """
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        run_factor_mining_pipeline = _import_runner("run_factor_mining_pipeline")
        options_cls = _import_runner("FactorMiningOptions")
        data = request.get_json(silent=True) or {}
        demo = bool(data.get("demo")) or request.headers.get("X-Factor-Demo", "").lower() in ("1", "true", "yes")
        if not demo and FACTOR_DEMO_MODE:
            demo = True
        options = options_cls(
            start_date=data.get("start_date"),
            end_date=data.get("end_date"),
            max_stocks=data.get("max_stocks"),
            pool_id=data.get("pool_id"),
            backtest_mode=data.get("backtest_mode"),
            initial_capital=data.get("initial_capital"),
            save_task=True,
            demo=demo,
        )
        res = run_factor_mining_pipeline(
            data.get("prompt") or data.get("user_prompt"),
            options,
        )
        return jsonify(_json_safe(res))
    except Exception as e:
        _log_err("[因子挖掘] 接口异常: %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/tasks", methods=["GET", "OPTIONS"])
def factor_mining_tasks_list():
    """历史任务摘要列表（服务端 JSON 存储）。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        try:
            from factor_mining.runner import list_factor_tasks
        except ImportError:
            try:
                from backend.factor_mining.runner import list_factor_tasks
            except ImportError:
                from factor_mining.runner import list_factor_tasks
        limit = int(request.args.get("limit") or 50)
        limit = max(1, min(limit, 100))
        tasks = list_factor_tasks(limit=limit)
        return jsonify({"code": 200, "message": "ok", "data": {"tasks": tasks}})
    except Exception as e:
        _log_err("[因子挖掘任务列表] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


def _strip_factor_task_fills(task):
    """深拷贝任务并去掉模拟账户成交明细（首包体积小，便于前端先渲染）。"""
    if not task:
        return task
    t = copy.deepcopy(task)
    data = t.get("data") or {}
    bt = dict(data.get("backtests") or {})
    acc = bt.get("account_sim")
    had_fills = False
    if isinstance(acc, dict):
        af = acc.get("account_fills")
        if isinstance(af, list) and len(af) > 0:
            had_fills = True
            nacc = dict(acc)
            nacc["account_fills"] = []
            nacc["fills_deferred"] = True
            bt["account_sim"] = nacc
    top_af = data.get("account_fills") if isinstance(data, dict) else None
    if isinstance(top_af, list) and len(top_af) > 0:
        had_fills = True
    data = dict(data)
    if had_fills and isinstance(bt.get("account_sim"), dict) and not bt["account_sim"].get("fills_deferred"):
        nacc = dict(bt["account_sim"])
        nacc["account_fills"] = []
        nacc["fills_deferred"] = True
        bt["account_sim"] = nacc
    data["backtests"] = bt
    if had_fills:
        data["account_fills"] = []
        data["fills_deferred"] = True
    t["data"] = data
    return t


def _extract_account_fills_from_task(task):
    """从完整任务中取出模拟账户成交明细（第二段接口）。"""
    if not task:
        return {"account_fills": [], "fills_total": 0}
    data = task.get("data") or {}
    bt = data.get("backtests") or {}
    acc = bt.get("account_sim") or {}
    fills = acc.get("account_fills")
    if fills is None:
        fills = data.get("account_fills") or []
    if not isinstance(fills, list):
        fills = []
    total = acc.get("fills_total")
    if total is None:
        total = len(fills)
    try:
        total = int(total)
    except (TypeError, ValueError):
        total = len(fills)
    return {"account_fills": fills, "fills_total": total}


@factor_http_bp.route("/api/factor-mining/tasks/<task_id>/account-fills", methods=["GET", "OPTIONS"])
def factor_mining_task_account_fills(task_id):
    """仅返回模拟账户成交明细（第二段请求，体积大时与详情首包拆分）。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        try:
            from factor_mining.runner import get_factor_task
        except ImportError:
            from backend.factor_mining.runner import get_factor_task
        t = get_factor_task(task_id)
        if not t:
            return jsonify({"code": 404, "message": "任务不存在"}), 404
        payload = _extract_account_fills_from_task(t)
        return jsonify({"code": 200, "message": "ok", "data": payload})
    except Exception as e:
        _log_err("[因子挖掘任务成交明细] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/tasks/<task_id>", methods=["GET", "OPTIONS"])
def factor_mining_task_detail(task_id):
    """单条历史任务详情（含图表数据）。支持 ?lite=1 去掉模拟账户成交明细，与 /account-fills 分段加载。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    t0 = time.perf_counter()
    t0_wall = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime())
    try:
        _log_info("[因子挖掘任务详情] 入口 task_id=%s wall=%s perf=%.6f" % (task_id, t0_wall, t0))
        try:
            from factor_mining.runner import get_factor_task
        except ImportError:
            from backend.factor_mining.runner import get_factor_task
        t = get_factor_task(task_id)
        t_after_get = time.perf_counter()
        get_ms = (t_after_get - t0) * 1000.0
        if not t:
            total_ms = (t_after_get - t0) * 1000.0
            _log_info("[因子挖掘任务详情] 出口 task_id=%s 404 get_ms=%.1f total_ms=%.1f" % (task_id, get_ms, total_ms))
            return jsonify({"code": 404, "message": "任务不存在"}), 404
        lite = request.args.get("lite", "").lower() in ("1", "true", "yes")
        if lite:
            t = _strip_factor_task_fills(t)
        resp = jsonify({"code": 200, "message": "ok", "data": t})
        t_end = time.perf_counter()
        total_ms = (t_end - t0) * 1000.0
        json_ms = (t_end - t_after_get) * 1000.0
        _log_info(
            "[因子挖掘任务详情] 出口 task_id=%s get_ms=%.1f jsonify_ms=%.1f total_ms=%.1f"
            % (task_id, get_ms, json_ms, total_ms)
        )
        resp.headers["X-Server-Get-Ms"] = "%.2f" % get_ms
        resp.headers["X-Server-Process-Ms"] = "%.2f" % total_ms
        return resp
    except Exception as e:
        _log_err("[因子挖掘任务详情] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/tasks/<task_id>", methods=["DELETE", "OPTIONS"])
def factor_mining_task_delete(task_id):
    """删除单条历史任务。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _deny_unless_demo_write()
    if denied:
        return denied
    try:
        try:
            from factor_mining.runner import delete_factor_task
        except ImportError:
            from backend.factor_mining.runner import delete_factor_task
        ok = delete_factor_task(task_id)
        if not ok:
            return jsonify({"code": 404, "message": "任务不存在或删除失败"}), 404
        return jsonify({"code": 200, "message": "删除成功"})
    except Exception as e:
        _log_err("[因子挖掘任务删除] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/prompt-examples", methods=["GET", "OPTIONS"])
def factor_mining_prompt_examples_list():
    """因子需求样例列表（表 factor_mining_prompt_examples）。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        try:
            from factor_mining.runner import list_prompt_examples
        except ImportError:
            from backend.factor_mining.runner import list_prompt_examples
        examples = list_prompt_examples()
        return jsonify({"code": 200, "message": "ok", "data": {"examples": examples}})
    except Exception as e:
        _log_err("[因子挖掘样例列表] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/prompt-examples", methods=["POST", "OPTIONS"])
def factor_mining_prompt_examples_add():
    """新增样例：JSON { pool_id, requirement, title? }，落盘至子系统 data 目录。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _deny_unless_demo_write()
    if denied:
        return denied
    try:
        try:
            from factor_mining.runner import add_prompt_example_record
        except ImportError:
            from backend.factor_mining.runner import add_prompt_example_record
        data = request.get_json(silent=True) or {}
        rec, err = add_prompt_example_record(
            data.get("pool_id"),
            data.get("requirement"),
            title=data.get("title"),
        )
        if err:
            return jsonify({"code": 400, "message": err}), 400
        return jsonify({"code": 200, "message": "ok", "data": {"example": rec}})
    except Exception as e:
        _log_err("[因子挖掘样例新增] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/prompt-examples/<example_id>", methods=["DELETE", "OPTIONS"])
def factor_mining_prompt_examples_delete(example_id):
    """删除一条服务端存储的样例。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _deny_unless_demo_write()
    if denied:
        return denied
    try:
        try:
            from factor_mining.runner import delete_prompt_example_record
        except ImportError:
            from backend.factor_mining.runner import delete_prompt_example_record
        ok = delete_prompt_example_record(example_id)
        if not ok:
            return jsonify({"code": 404, "message": "样例不存在或无法删除"}), 404
        return jsonify({"code": 200, "message": "删除成功"})
    except Exception as e:
        _log_err("[因子挖掘样例删除] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/pools", methods=["GET", "OPTIONS"])
def factor_mining_pools_list():
    """标的池列表（表 factor_mining_pools）。?for_select=1 仅返回已启用。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        try:
            from factor_mining.runner import list_factor_mining_pools
        except ImportError:
            from backend.factor_mining.runner import list_factor_mining_pools
        fs = request.args.get("for_select", "").lower() in ("1", "true", "yes")
        pools = list_factor_mining_pools(for_select=fs)
        return jsonify({"code": 200, "message": "ok", "data": {"pools": pools}})
    except Exception as e:
        _log_err("[因子挖掘标的池列表] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/pools", methods=["POST", "OPTIONS"])
def factor_mining_pools_add():
    """新增标的池：JSON { name, index_code, desc? }（写入 deletable=1 的可删记录）。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _deny_unless_demo_write()
    if denied:
        return denied
    try:
        try:
            from factor_mining.runner import add_factor_mining_pool
        except ImportError:
            from backend.factor_mining.runner import add_factor_mining_pool
        data = request.get_json(silent=True) or {}
        rec, err = add_factor_mining_pool(
            data.get("name"),
            data.get("index_code"),
            desc=data.get("desc"),
        )
        if err:
            return jsonify({"code": 400, "message": err}), 400
        return jsonify({"code": 200, "message": "ok", "data": {"pool": rec}})
    except Exception as e:
        _log_err("[因子挖掘标的池新增] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/pools/<pool_id>", methods=["PATCH", "DELETE", "OPTIONS"])
def factor_mining_pool_item(pool_id):
    """PATCH { enabled: bool }；DELETE 仅当表字段 deletable=1 时可删。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    denied = _deny_unless_demo_write()
    if denied:
        return denied
    try:
        try:
            from factor_mining.runner import delete_factor_mining_pool, set_factor_mining_pool_enabled
        except ImportError:
            from backend.factor_mining.runner import delete_factor_mining_pool, set_factor_mining_pool_enabled
        if request.method == "DELETE":
            ok, reason = delete_factor_mining_pool(pool_id)
            if not ok:
                if reason == "protected":
                    return jsonify({"code": 403, "message": "该标的池不允许删除"}), 403
                return jsonify({"code": 404, "message": "标的池不存在"}), 404
            return jsonify({"code": 200, "message": "删除成功"})
        data = request.get_json(silent=True) or {}
        if "enabled" not in data:
            return jsonify({"code": 400, "message": "请提供 enabled 字段"}), 400
        ok = set_factor_mining_pool_enabled(pool_id, bool(data.get("enabled")))
        if not ok:
            return jsonify({"code": 404, "message": "标的池不存在"}), 404
        return jsonify({"code": 200, "message": "ok"})
    except Exception as e:
        _log_err("[因子挖掘标的池操作] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


@factor_http_bp.route("/api/factor-mining/pools/<pool_id>/constituents", methods=["GET", "OPTIONS"])
def factor_mining_pool_constituents(pool_id):
    """成分股清单 + 最近交易日行情快照。?limit= 默认 500，最大 2000。"""
    if request.method == "OPTIONS":
        return jsonify({"status": "ok"}), 200
    try:
        try:
            from factor_mining.runner import get_factor_mining_pool_constituents
        except ImportError:
            from backend.factor_mining.runner import get_factor_mining_pool_constituents
        try:
            lim = int(request.args.get("limit") or 500)
        except (TypeError, ValueError):
            lim = 500
        data, err = get_factor_mining_pool_constituents(pool_id, limit=lim)
        if err:
            return jsonify({"code": 400, "message": err}), 400
        return jsonify({"code": 200, "message": "ok", "data": data})
    except Exception as e:
        _log_err("[因子挖掘成分股] %s" % str(e)[:200])
        return jsonify({"code": 500, "message": str(e)}), 500


def register_routes(app, socketio=None):
    app.register_blueprint(factor_http_bp)
    return app
