"""债券报价助手 API 路由注册。"""

import csv
import io
import re
import time
from datetime import date, datetime, timezone
from urllib.parse import quote

from flask import Response, jsonify, request

try:
    from systems.bond_quote.bond_llm_config import (
        bond_resolve_parse_model,
    )
    from systems.bond_quote.bond_service import (
        adopt_quote as bond_adopt_quote,
    )
    from systems.bond_quote.bond_service import (
        clear_parse_success_stats as bond_clear_parse_success_stats,
    )
    from systems.bond_quote.bond_service import (
        clear_parse_timing_stats as bond_clear_parse_timing_stats,
    )
    from systems.bond_quote.bond_service import (
        count_unparsed_chat_logs as bond_count_unparsed_chat_logs,
    )
    from systems.bond_quote.bond_service import (
        delete_quote as bond_delete_quote,
    )
    from systems.bond_quote.bond_service import (
        get_bond_info_panel as bond_get_bond_info_panel,
    )
    from systems.bond_quote.bond_service import (
        get_chat_logs as bond_get_chat_logs,
    )
    from systems.bond_quote.bond_service import (
        get_final_quotes as bond_get_final_quotes,
    )
    from systems.bond_quote.bond_service import (
        get_parse_success_stats as bond_get_parse_success_stats,
    )
    from systems.bond_quote.bond_service import (
        get_parse_timing_stats as bond_get_parse_timing_stats,
    )
    from systems.bond_quote.bond_service import (
        get_quote_flywheel_summary as bond_flywheel_summary,
    )
    from systems.bond_quote.bond_service import (
        get_room_name as bond_get_room_name,
    )
    from systems.bond_quote.bond_service import (
        get_room_parsed_display_items as bond_get_room_parsed_display_items,
    )
    from systems.bond_quote.bond_service import (
        get_rooms as bond_get_rooms,
    )
    from systems.bond_quote.bond_service import (
        list_quote_flywheel_samples as bond_flywheel_list_samples,
    )
    from systems.bond_quote.bond_service import (
        record_parse_timing_log as bond_record_parse_timing_log,
    )
    from systems.bond_quote.bond_service import (
        record_quote_flywheel_after_adopt as bond_record_flywheel_adopt,
    )
    from systems.bond_quote.bond_service import (
        reject_quote_parse_flywheel as bond_flywheel_reject_parse,
    )
    from systems.bond_quote.bond_service import (
        reset_bond_demo as bond_reset_demo,
    )
    from systems.bond_quote.bond_service import (
        reset_room_dynamic_demo as bond_reset_room_dynamic_demo,
    )
    from systems.bond_quote.bond_service import (
        run_parse_for_room as bond_run_parse,
    )
except ImportError:
    from backend.systems.bond_quote.bond_llm_config import (
        bond_resolve_parse_model,
    )
    from backend.systems.bond_quote.bond_service import (
        adopt_quote as bond_adopt_quote,
    )
    from backend.systems.bond_quote.bond_service import (
        clear_parse_success_stats as bond_clear_parse_success_stats,
    )
    from backend.systems.bond_quote.bond_service import (
        clear_parse_timing_stats as bond_clear_parse_timing_stats,
    )
    from backend.systems.bond_quote.bond_service import (
        count_unparsed_chat_logs as bond_count_unparsed_chat_logs,
    )
    from backend.systems.bond_quote.bond_service import (
        delete_quote as bond_delete_quote,
    )
    from backend.systems.bond_quote.bond_service import (
        get_bond_info_panel as bond_get_bond_info_panel,
    )
    from backend.systems.bond_quote.bond_service import (
        get_chat_logs as bond_get_chat_logs,
    )
    from backend.systems.bond_quote.bond_service import (
        get_final_quotes as bond_get_final_quotes,
    )
    from backend.systems.bond_quote.bond_service import (
        get_parse_success_stats as bond_get_parse_success_stats,
    )
    from backend.systems.bond_quote.bond_service import (
        get_parse_timing_stats as bond_get_parse_timing_stats,
    )
    from backend.systems.bond_quote.bond_service import (
        get_quote_flywheel_summary as bond_flywheel_summary,
    )
    from backend.systems.bond_quote.bond_service import (
        get_room_name as bond_get_room_name,
    )
    from backend.systems.bond_quote.bond_service import (
        get_room_parsed_display_items as bond_get_room_parsed_display_items,
    )
    from backend.systems.bond_quote.bond_service import (
        get_rooms as bond_get_rooms,
    )
    from backend.systems.bond_quote.bond_service import (
        list_quote_flywheel_samples as bond_flywheel_list_samples,
    )
    from backend.systems.bond_quote.bond_service import (
        record_parse_timing_log as bond_record_parse_timing_log,
    )
    from backend.systems.bond_quote.bond_service import (
        record_quote_flywheel_after_adopt as bond_record_flywheel_adopt,
    )
    from backend.systems.bond_quote.bond_service import (
        reject_quote_parse_flywheel as bond_flywheel_reject_parse,
    )
    from backend.systems.bond_quote.bond_service import (
        reset_bond_demo as bond_reset_demo,
    )
    from backend.systems.bond_quote.bond_service import (
        reset_room_dynamic_demo as bond_reset_room_dynamic_demo,
    )
    from backend.systems.bond_quote.bond_service import (
        run_parse_for_room as bond_run_parse,
    )


def _json_safe(val):
    if val is None:
        return None
    if isinstance(val, (str, int, float, bool)):
        return val
    if isinstance(val, datetime):
        return val.strftime("%Y-%m-%d %H:%M:%S")
    if isinstance(val, date):
        return val.strftime("%Y-%m-%d")
    if isinstance(val, dict):
        return {str(k): _json_safe(v) for k, v in val.items()}
    if isinstance(val, (list, tuple, set)):
        return [_json_safe(v) for v in val]
    return str(val)


def _dataframe_to_markdown(df) -> str:
    """将表格转为 Markdown，供 Agent 对话携带语料。"""
    cols = [str(c) for c in df.columns.tolist()]
    lines = [
        "| " + " | ".join(cols) + " |",
        "| " + " | ".join(["---"] * len(cols)) + " |",
    ]
    for _, row in df.iterrows():
        cells = []
        for c in cols:
            try:
                val = row[c]
            except Exception:
                val = ""
            if val is None:
                val = ""
            s = str(val).replace("\r\n", "\n").replace("\n", " ").replace("|", "\\|").strip()
            if s.lower() == "nan":
                s = ""
            cells.append(s)
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def _parse_upload_table_file(filename: str, raw: bytes) -> dict:
    """解析上传的 xlsx/xls/csv，返回 markdown 文本与行数。"""
    import pandas as pd

    name = (filename or "upload").strip() or "upload"
    lower = name.lower()
    bio = io.BytesIO(raw)
    if lower.endswith(".csv"):
        df = pd.read_csv(bio, dtype=str, keep_default_na=False)
    elif lower.endswith((".xlsx", ".xls")):
        df = pd.read_excel(bio, dtype=str, engine="openpyxl" if lower.endswith(".xlsx") else None)
        df = df.fillna("")
    else:
        raise ValueError("仅支持 .xlsx / .xls / .csv")
    if df is None or df.empty:
        raise ValueError("表格为空")
    # 统一列名为字符串
    df.columns = [str(c).strip() for c in df.columns]
    md = _dataframe_to_markdown(df)
    return {
        "filename": name,
        "row_count": int(len(df)),
        "columns": list(df.columns),
        "markdown": md,
    }


def _bond_export_excel_stream(room_id):
    """生成当前群最终报价的 CSV 文件流（Excel 可打开）。"""
    rows = bond_get_final_quotes(room_id)
    if not rows:
        return None
    buf = io.StringIO()
    writer = csv.writer(buf)
    writer.writerow(
        ["销售姓名", "机构名称", "账户", "券", "标位(%)", "投标量(万)", "限比", "避开", "自定义备注", "报价时间"]
    )
    for r in rows:
        writer.writerow(
            [
                r.get("trader_name") or r.get("trader_wxid") or "",
                r.get("institution_name") or "",
                r.get("account") or "",
                r.get("tranche_name") or "",
                r.get("bid_rate"),
                r.get("bid_quantity"),
                r.get("limit_ratio") or "",
                r.get("avoid_institution") or "",
                r.get("custom_remark") or "",
                (r.get("quote_time") or r.get("update_time") or r.get("create_time") or ""),
            ]
        )
    buf.seek(0)
    return buf.getvalue().encode("utf-8-sig")


def register_bond_quote_routes(app):
    @app.route("/api/bond/rooms", methods=["GET", "OPTIONS"])
    def api_bond_rooms():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        try:
            rows = bond_get_rooms()
            return jsonify({"code": 200, "data": _json_safe(rows)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": []}), 500

    @app.route("/api/bond/room/<room_id>/demo-prepare", methods=["POST", "OPTIONS"])
    def api_bond_room_demo_prepare(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id"}), 400
        try:
            ok, msg = bond_reset_room_dynamic_demo(room_id)
            if not ok:
                return jsonify({"code": 500, "message": msg}), 500
            return jsonify({"code": 200, "message": msg})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500

    @app.route("/api/bond/reset-init", methods=["POST", "OPTIONS"])
    def api_bond_reset_init():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        import os

        # 公开演示默认拒绝；须显式开启 BOND_ALLOW_DEMO_DB_WRITE=1（仅本地 dryrun）
        if (os.getenv("BOND_ALLOW_DEMO_DB_WRITE") or "").strip() not in ("1", "true", "TRUE", "yes"):
            return jsonify(
                {
                    "code": 403,
                    "message": "拒绝恢复初始化：请设置 BOND_ALLOW_DEMO_DB_WRITE=1，并确认仅指向本地 dryrun/演示库。",
                }
            ), 403
        try:
            ok, msg = bond_reset_demo()
            if not ok:
                return jsonify({"code": 500, "message": msg}), 500
            return jsonify({"code": 200, "message": msg})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500

    @app.route("/api/bond/room/<room_id>/chat", methods=["GET", "OPTIONS"])
    def api_bond_room_chat(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id", "data": []}), 400
        date_str = (request.args.get("date") or "").strip() or date.today().isoformat()
        before_hour = request.args.get("before_hour", type=int)
        after_hour = request.args.get("after_hour", type=int)
        before_time = None
        after_time = None
        if before_hour is not None and 9 <= before_hour <= 15:
            before_time = "%s %02d:00:00" % (date_str, before_hour)
        if after_hour is not None and 9 <= after_hour <= 14:
            after_time = "%s %02d:00:00" % (date_str, after_hour)
        try:
            rows = bond_get_chat_logs(room_id, before_time=before_time, after_time=after_time)
            return jsonify({"code": 200, "data": _json_safe(rows)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": []}), 500

    @app.route("/api/bond/room/<room_id>/bond-panel", methods=["GET", "OPTIONS"])
    def api_bond_room_bond_panel(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id", "data": {}}), 400
        try:
            panel = bond_get_bond_info_panel(room_id)
            return jsonify({"code": 200, "data": _json_safe(panel)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/room/<room_id>/parse-queue", methods=["GET", "OPTIONS"])
    def api_bond_room_parse_queue(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id", "data": {}}), 400
        date_str = (request.args.get("date") or "").strip() or date.today().isoformat()
        before_hour = request.args.get("before_hour", type=int)
        after_hour = request.args.get("after_hour", type=int)
        if before_hour is None or before_hour < 9 or before_hour > 15:
            return jsonify({"code": 400, "message": "缺少或无效 before_hour(9~15)", "data": {}}), 400
        before_time = "%s %02d:00:00" % (date_str, before_hour)
        after_time = (
            "%s %02d:00:00" % (date_str, after_hour) if (after_hour is not None and 9 <= after_hour <= 14) else None
        )
        try:
            n = bond_count_unparsed_chat_logs(room_id, before_time=before_time, after_time=after_time)
            return jsonify({"code": 200, "data": {"total": n}})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/room/<room_id>/parse-results", methods=["GET", "OPTIONS"])
    def api_bond_room_parse_results(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id", "data": []}), 400
        date_str = (request.args.get("date") or "").strip() or date.today().isoformat()
        before_hour = request.args.get("before_hour", type=int)
        after_hour = request.args.get("after_hour", type=int)
        if before_hour is None or before_hour < 9 or before_hour > 15:
            return jsonify({"code": 400, "message": "缺少或无效 before_hour(9~15)", "data": []}), 400
        before_time = "%s %02d:00:00" % (date_str, before_hour)
        after_time = (
            "%s %02d:00:00" % (date_str, after_hour) if (after_hour is not None and 9 <= after_hour <= 14) else None
        )
        try:
            items = bond_get_room_parsed_display_items(room_id, before_time=before_time, after_time=after_time)
            return jsonify({"code": 200, "data": _json_safe(items)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": []}), 500

    @app.route("/api/bond/room/<room_id>/parse", methods=["POST", "OPTIONS"])
    def api_bond_room_parse(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id", "data": {}}), 400
        data = request.get_json(silent=True) or {}
        date_str = (data.get("date") or request.args.get("date") or "").strip() or date.today().isoformat()
        before_hour = data.get("before_hour") or request.args.get("before_hour", type=int)
        after_hour = data.get("after_hour") or request.args.get("after_hour", type=int)
        if before_hour is None or before_hour < 9 or before_hour > 15:
            return jsonify({"code": 400, "message": "缺少或无效 before_hour(9~15)", "data": {}}), 400
        limit = data.get("limit")
        only_chat_log_id = data.get("chat_log_id") or data.get("only_chat_log_id")
        session_id = (data.get("session_id") or data.get("parse_session_id") or "").strip() or None
        batch_no = data.get("batch_no")
        try:
            batch_no = int(batch_no) if batch_no is not None else None
        except (TypeError, ValueError):
            batch_no = None
        _dbg = data.get("debug")
        model_provider, model_id = bond_resolve_parse_model(
            data.get("model_id") or data.get("model"),
            data.get("model_provider") or data.get("provider"),
        )
        diag = [] if _dbg in (True, 1, "1", "true", "True") else None
        t_api = time.perf_counter()
        try:
            results = bond_run_parse(
                room_id,
                date_str,
                before_hour,
                after_hour if (after_hour and 9 <= after_hour <= 14) else None,
                parse_opts={
                    "limit": limit,
                    "diagnostics": diag,
                    "model_id": model_id,
                    "model_provider": model_provider,
                    "session_id": session_id,
                    "only_chat_log_id": only_chat_log_id,
                },
            )
            if diag is not None:
                diag.append(
                    {
                        "step": "api_route_total",
                        "elapsed_ms": int((time.perf_counter() - t_api) * 1000),
                    }
                )
                # 兼容历史返回结构：旧逻辑可能直接返回 list（items），避免 debug 下二次触发 500
                if isinstance(results, dict):
                    results["diagnostics"] = diag
                elif isinstance(results, list):
                    results = {
                        "items": results,
                        "queue_remaining": None,
                        "batch_processed": len(results),
                        "diagnostics": diag,
                    }
                else:
                    results = {
                        "items": [],
                        "queue_remaining": None,
                        "batch_processed": 0,
                        "diagnostics": diag,
                    }
            return jsonify({"code": 200, "data": _json_safe(results)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/room/<room_id>/quotes", methods=["GET", "OPTIONS"])
    def api_bond_room_quotes(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id", "data": []}), 400
        try:
            rows = bond_get_final_quotes(room_id)
            return jsonify({"code": 200, "data": _json_safe(rows)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": []}), 500

    @app.route("/api/bond/room/<room_id>/adopt", methods=["POST", "OPTIONS"])
    def api_bond_room_adopt(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id"}), 400
        data = request.get_json(silent=True) or {}
        tranche_name = data.get("tranche_name") or data.get("trancheName")
        trader_wxid = data.get("trader_wxid") or data.get("traderWxid")
        institution_name = data.get("institution_name") or data.get("institutionName")
        fields = {}
        for k in (
            "account",
            "bid_rate",
            "bid_quantity",
            "volume_raw",
            "limit_ratio",
            "avoid_institution",
            "custom_remark",
            "holding_type",
            "status",
            "original_text",
            "last_chat_log_id",
            "last_parse_result_id",
        ):
            v = data.get(k) or data.get(
                k.replace("_", "").replace("bidrate", "bid_rate").replace("bidquantity", "bid_quantity")
            )
            if v is not None:
                fields[k] = v
        try:
            row_id = bond_adopt_quote(room_id, tranche_name, trader_wxid, institution_name, **fields)
            if row_id is None:
                return jsonify({"code": 400, "message": "采纳失败或参数不完整"}), 400
            fw_pol = data.get("flywheel_polarity")
            fw_act = (data.get("flywheel_action") or "").strip()
            if fw_pol is not None and fw_act in ("adopt_raw", "adopt_edited", "final_quote_edit"):
                try:
                    fp = int(fw_pol)
                except (TypeError, ValueError):
                    fp = None
                if fp in (1, 2):
                    bond_record_flywheel_adopt(room_id, fp, fw_act, data, row_id)
            return jsonify({"code": 200, "data": {"id": row_id}})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500

    @app.route("/api/bond/room/<room_id>/flywheel/reject", methods=["POST", "OPTIONS"])
    def api_bond_room_flywheel_reject(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id"}), 400
        data = request.get_json(silent=True) or {}
        chat_log_id = data.get("chat_log_id") or data.get("last_chat_log_id")
        parse_result_id = data.get("parse_result_id") or data.get("last_parse_result_id")
        reject_reason = (data.get("reject_reason") or data.get("reason") or "").strip()
        raw_message = data.get("raw_message")
        if not chat_log_id or not parse_result_id:
            return jsonify({"code": 400, "message": "需要 chat_log_id 与 parse_result_id"}), 400
        try:
            ok = bond_flywheel_reject_parse(room_id, chat_log_id, parse_result_id, reject_reason, raw_message)
            if not ok:
                return jsonify({"code": 500, "message": "记录失败（请确认已执行 sql/init_bond_all.sql）"}), 500
            return jsonify({"code": 200, "message": "已记录为反样本"})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500

    @app.route("/api/bond/parse-stats", methods=["GET", "OPTIONS"])
    def api_bond_parse_stats():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        try:
            return jsonify({"code": 200, "data": _json_safe(bond_get_parse_timing_stats())})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/parse-success-stats", methods=["GET", "OPTIONS"])
    def api_bond_parse_success_stats():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        try:
            return jsonify({"code": 200, "data": _json_safe(bond_get_parse_success_stats())})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/parse-stats/clear", methods=["POST", "OPTIONS"])
    def api_bond_parse_stats_clear():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        ok, msg = bond_clear_parse_timing_stats()
        if not ok:
            return jsonify({"code": 500, "message": msg}), 500
        return jsonify({"code": 200, "message": msg})

    @app.route("/api/bond/parse-success-stats/clear", methods=["POST", "OPTIONS"])
    def api_bond_parse_success_stats_clear():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        ok, msg = bond_clear_parse_success_stats()
        if not ok:
            return jsonify({"code": 500, "message": msg}), 500
        return jsonify({"code": 200, "message": msg})

    @app.route("/api/bond/parse-stats/session", methods=["POST", "OPTIONS"])
    def api_bond_parse_stats_session():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        data = request.get_json(silent=True) or {}
        session_id = (data.get("session_id") or "").strip()
        room_id = (data.get("room_id") or "").strip()
        if not session_id or not room_id:
            return jsonify({"code": 400, "message": "需要 session_id 与 room_id"}), 400
        try:
            elapsed_ms = int(data.get("elapsed_ms") or 0)
        except (TypeError, ValueError):
            elapsed_ms = 0
        date_str = (data.get("date") or data.get("date_str") or "").strip() or None
        try:
            batch_count = int(data.get("batch_count") or 0)
        except (TypeError, ValueError):
            batch_count = 0
        try:
            logs_processed = int(data.get("logs_processed") or 0)
        except (TypeError, ValueError):
            logs_processed = 0
        model_provider, model_id = bond_resolve_parse_model(
            data.get("model_id") or data.get("model"),
            data.get("model_provider") or data.get("provider"),
        )
        ok = bond_record_parse_timing_log(
            "session",
            session_id,
            room_id,
            elapsed_ms,
            timing_opts={
                "date_str": date_str,
                "batch_no": batch_count,
                "logs_processed": logs_processed,
                "queue_remaining": 0,
                "model_id": model_id,
            },
        )
        if not ok:
            return jsonify({"code": 500, "message": "记录失败（请确认已创建 bond_parse_timing_log 表）"}), 500
        return jsonify({"code": 200, "message": "ok"})

    @app.route("/api/bond/flywheel/summary", methods=["GET", "OPTIONS"])
    def api_bond_flywheel_summary():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        try:
            s = bond_flywheel_summary()
            return jsonify({"code": 200, "data": _json_safe(s)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/flywheel/samples", methods=["GET", "OPTIONS"])
    def api_bond_flywheel_samples():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        page = request.args.get("page", default=1, type=int)
        page_size = request.args.get("page_size", default=20, type=int)
        polarity = request.args.get("polarity", type=int)
        if polarity not in (None, 1, 2):
            polarity = None
        try:
            data = bond_flywheel_list_samples(page=page, page_size=page_size, polarity=polarity)
            return jsonify({"code": 200, "data": _json_safe(data)})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e), "data": {}}), 500

    @app.route("/api/bond/room/<room_id>/quotes/<int:quote_id>", methods=["DELETE", "OPTIONS"])
    def api_bond_room_quote_delete(room_id, quote_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id"}), 400
        try:
            ok = bond_delete_quote(room_id, quote_id)
            if not ok:
                return jsonify({"code": 404, "message": "记录不存在或已删除"}), 404
            return jsonify({"code": 200, "message": "已删除"})
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500

    @app.route("/api/bond/room/<room_id>/export-excel", methods=["GET", "OPTIONS"])
    def api_bond_room_export_excel(room_id):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        room_id = (room_id or "").strip()
        if not room_id:
            return jsonify({"code": 400, "message": "缺少 room_id"}), 400
        try:
            content = _bond_export_excel_stream(room_id)
            if content is None:
                return jsonify({"code": 200, "message": "暂无数据"}), 200
            room_name = bond_get_room_name(room_id) or room_id
            safe_name = re.sub(r'[\\/:*?"<>|]', "_", room_name).strip() or room_id
            ts = date.today().strftime("%m%d") + datetime.now(timezone.utc).strftime("%H%M")
            filename = "%s_%s.csv" % (safe_name, ts)
            return Response(
                content,
                mimetype="text/csv; charset=utf-8",
                headers={"Content-Disposition": 'attachment; filename="%s"' % quote(filename)},
            )
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500

    @app.route("/api/bond/agent/upload-tables", methods=["POST", "OPTIONS"])
    def api_bond_agent_upload_tables():
        """Agent 对话：上传一个或多个 Excel/CSV，转为 Markdown 表格文本。"""
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        files = request.files.getlist("files") or request.files.getlist("file")
        if not files:
            return jsonify({"code": 400, "message": "请选择至少一个 .xlsx / .xls / .csv 文件"}), 400
        items = []
        errors = []
        max_files = 20
        max_bytes = 8 * 1024 * 1024
        for f in files[:max_files]:
            fname = (getattr(f, "filename", None) or "").strip()
            if not fname:
                continue
            raw = f.read() or b""
            if len(raw) > max_bytes:
                errors.append("%s：单文件超过 8MB" % fname)
                continue
            try:
                items.append(_parse_upload_table_file(fname, raw))
            except Exception as ex:
                errors.append("%s：%s" % (fname, str(ex)[:200]))
        if not items:
            return jsonify(
                {
                    "code": 400,
                    "message": "没有成功解析的表格：" + ("；".join(errors) if errors else "未知错误"),
                    "data": {"items": [], "errors": errors},
                }
            ), 400
        return jsonify(
            {
                "code": 200,
                "message": "ok",
                "data": {
                    "items": items,
                    "errors": errors,
                    "file_count": len(items),
                },
            }
        )
