"""外部 Agent Skills 调用的无状态解析 API（/api/v1/parse/*）。"""

from datetime import datetime
from urllib.parse import quote

from flask import Response, jsonify, request

try:
    from systems.bond_quote.bond_bccp import (
        BCCP_SCHEMA_VERSION,
        bccp_schema_document,
        validate_and_normalize_bccp,
    )
    from systems.bond_quote.bond_bccp_templates import (
        TEMPLATE_FORMATS,
        TEMPLATE_VARIANTS,
        list_templates_meta,
        render_template,
        render_template_for_api,
    )
    from systems.bond_quote.bond_stateless_service import run_stateless_batch
except ImportError:
    from backend.systems.bond_quote.bond_bccp import (
        BCCP_SCHEMA_VERSION,
        bccp_schema_document,
        validate_and_normalize_bccp,
    )
    from backend.systems.bond_quote.bond_bccp_templates import (
        list_templates_meta,
        render_template,
        render_template_for_api,
    )
    from backend.systems.bond_quote.bond_stateless_service import run_stateless_batch

try:
    from backend.config.settings import bond_parse_skills_api_key
except ImportError:
    try:
        from config.settings import bond_parse_skills_api_key
    except ImportError:

        def bond_parse_skills_api_key():
            return None


def _json_safe(val):
    if val is None:
        return None
    if isinstance(val, (str, int, float, bool)):
        return val
    if isinstance(val, datetime):
        return val.strftime("%Y-%m-%d %H:%M:%S")
    if isinstance(val, dict):
        return {str(k): _json_safe(v) for k, v in val.items()}
    if isinstance(val, (list, tuple)):
        return [_json_safe(v) for v in val]
    return str(val)


def _extract_bearer_token():
    auth = (request.headers.get("Authorization") or "").strip()
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return (request.headers.get("X-Api-Key") or "").strip() or None


def _skills_api_key_ok():
    """校验 Skills API Key；未配置密钥时开发模式放行并标记警告。"""
    expected = bond_parse_skills_api_key()
    if not expected:
        return True, "api-key-not-configured"
    token = _extract_bearer_token()
    if token and token == expected:
        return True, None
    return False, None


def _require_skills_key():
    ok, warn = _skills_api_key_ok()
    if not ok:
        return jsonify({"code": 401, "message": "无效或缺少 API Key（Authorization: Bearer <key>）"}), 401
    return None, warn


def register_v1_parse_routes(app):
    @app.route("/api/v1/parse/schema", methods=["GET", "OPTIONS"])
    def api_v1_parse_schema():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        return jsonify(
            {
                "code": 200,
                "data": bccp_schema_document(),
                "endpoints": {
                    "validate": "POST /api/v1/parse/validate",
                    "batch": "POST /api/v1/parse/batch",
                    "templates": "GET /api/v1/parse/templates",
                    "template": "GET /api/v1/parse/templates/<format>?variant=empty|sample",
                    "template_csv": "GET /api/v1/parse/template.csv?variant=empty|sample",
                },
            }
        )

    @app.route("/api/v1/parse/templates", methods=["GET", "OPTIONS"])
    def api_v1_parse_templates_list():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        return jsonify({"code": 200, "data": list_templates_meta()})

    @app.route("/api/v1/parse/templates/<fmt>", methods=["GET", "OPTIONS"])
    def api_v1_parse_templates_get(fmt):
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        variant = (request.args.get("variant") or "empty").strip().lower()
        as_json = request.args.get("as") == "json"
        try:
            if as_json:
                return jsonify({"code": 200, "data": render_template_for_api(fmt, variant)})
            content, mimetype, filename, _ = render_template(fmt, variant)
            if isinstance(content, str):
                body = content.encode("utf-8")
            else:
                body = content
            return Response(
                body,
                mimetype=mimetype,
                headers={"Content-Disposition": 'attachment; filename="%s"' % quote(filename)},
            )
        except ValueError as ve:
            return jsonify({"code": 400, "message": str(ve)}), 400
        except RuntimeError as re:
            return jsonify({"code": 500, "message": str(re)}), 500

    @app.route("/api/v1/parse/template.csv", methods=["GET", "OPTIONS"])
    def api_v1_parse_template_csv():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        variant = (request.args.get("variant") or "empty").strip().lower()
        try:
            content, mimetype, filename, _ = render_template("csv", variant)
            return Response(
                content,
                mimetype=mimetype,
                headers={"Content-Disposition": 'attachment; filename="%s"' % quote(filename)},
            )
        except ValueError as ve:
            return jsonify({"code": 400, "message": str(ve)}), 400

    @app.route("/api/v1/parse/validate", methods=["POST", "OPTIONS"])
    def api_v1_parse_validate():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        denied, warn = _require_skills_key()
        if denied:
            return denied
        payload = request.get_json(silent=True)
        ok, normalized, errors, warnings = validate_and_normalize_bccp(payload)
        resp = jsonify(
            {
                "code": 200 if ok else 400,
                "valid": ok,
                "errors": errors,
                "warnings": warnings,
                "message_count": len((normalized or {}).get("messages") or []) if ok else 0,
                "schema_version": BCCP_SCHEMA_VERSION,
            }
        )
        if warn:
            resp.headers["X-Auth-Warning"] = warn
        return resp, (200 if ok else 400)

    @app.route("/api/v1/parse/batch", methods=["POST", "OPTIONS"])
    def api_v1_parse_batch():
        if request.method == "OPTIONS":
            return jsonify({"status": "ok"}), 200
        denied, warn = _require_skills_key()
        if denied:
            return denied
        payload = request.get_json(silent=True)
        ok, normalized, errors, warnings = validate_and_normalize_bccp(payload)
        if not ok:
            return jsonify(
                {
                    "code": 400,
                    "message": "语料包校验失败",
                    "errors": errors,
                    "warnings": warnings,
                }
            ), 400

        parse_options = normalized.get("parse_options") or {}
        diag = [] if parse_options.get("debug") in (True, 1, "1", "true", "True") else None
        try:
            result = run_stateless_batch(normalized, diagnostics=diag)
            if warnings:
                result["warnings"] = list(result.get("warnings") or []) + warnings
            if diag is not None:
                result["diagnostics"] = diag
            resp = jsonify({"code": 200, "data": _json_safe(result)})
            if warn:
                resp.headers["X-Auth-Warning"] = warn
            return resp
        except ValueError as ve:
            return jsonify({"code": 400, "message": str(ve)}), 400
        except Exception as e:
            return jsonify({"code": 500, "message": str(e)}), 500
