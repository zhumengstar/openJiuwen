#!/usr/bin/env python3
"""Run a bounded, local-only synthetic chat smoke test for opsctl verify."""

from __future__ import annotations

import argparse
import getpass
import json
import logging
import os
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


LOGGER = logging.getLogger(__name__)


def configure_logging() -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter("%(message)s"))
    LOGGER.handlers.clear()
    LOGGER.addHandler(handler)
    LOGGER.setLevel(logging.INFO)
    LOGGER.propagate = False


def emit_json(payload: dict) -> None:
    LOGGER.info("%s", json.dumps(payload, ensure_ascii=False))


def emit_message(message: str) -> None:
    LOGGER.info("%s", message)


def read_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.is_file():
        return values
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        values[key.strip()] = value
    return values


def request_json(
    base_url: str,
    path: str,
    *,
    method: str = "GET",
    payload: dict | None = None,
    token: str = "",
    workspace_id: str = "",
    idempotency_key: str = "",
    timeout: float,
) -> tuple[int, dict]:
    headers = {"Accept": "application/json"}
    if payload is not None:
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if workspace_id:
        headers["X-Workspace-Id"] = urllib.parse.quote(workspace_id, safe="")
    if idempotency_key:
        headers["Idempotency-Key"] = idempotency_key
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    request = urllib.request.Request(
        f"{base_url.rstrip('/')}{path}",
        data=body,
        headers=headers,
        method=method,
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read()
            return response.status, json.loads(raw.decode("utf-8") or "{}") if raw else {}
    except urllib.error.HTTPError as exc:
        try:
            body = json.loads(exc.read().decode("utf-8") or "{}")
        except Exception:
            body = {}
        return exc.code, body
    except Exception as exc:
        return 0, {"error_type": type(exc).__name__}


def main() -> int:
    configure_logging()
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--env-file", required=True)
    parser.add_argument("--timeout", type=float, default=60.0)
    parser.add_argument("--interactive", action="store_true")
    args = parser.parse_args()

    env = read_env(Path(args.env_file))
    username = str(os.environ.get("OPSCTL_VERIFY_USERNAME") or "admin").strip() or "admin"
    if args.interactive:
        try:
            with open("/dev/tty", "r+", encoding="utf-8", errors="replace") as terminal:
                terminal.write("请输入Auth用户名，直接回车使用admin：")
                terminal.flush()
                username = terminal.readline().strip() or "admin"
                terminal.write("请输入Auth密码（输入时不会显示）：\n")
                terminal.flush()
                password = getpass.getpass("", stream=terminal)
        except OSError:
            emit_json(
                {
                    "ok": False,
                    "phase": "config",
                    "login_status": "not_attempted",
                    "error_code": "interactive_terminal_unavailable",
                }
            )
            return 2
        emit_message("已获取认证信息，正在登录本地Auth...")
    else:
        password = str(
            os.environ.get("OPSCTL_VERIFY_PASSWORD")
            or env.get("OPSCTL_VERIFY_PASSWORD")
            or env.get("AUTH_BOOTSTRAP_ADMIN_PASSWORD", "")
        )
    if not password:
        emit_json(
            {
                "ok": False,
                "phase": "config",
                "login_status": "not_attempted",
                "error_code": "password_missing",
            }
        )
        return 2

    status, login = request_json(
        args.base_url,
        "/auth/login",
        method="POST",
        payload={"username": username, "password": password},
        timeout=args.timeout,
    )
    token = str(login.get("token") or "")
    emit_json(
        {
            "step": "auth_login",
            "status_code": status,
            "ok": bool(status == 200 and token),
        }
    )
    if status != 200 or not token:
        emit_json(
            {
                "ok": False,
                "phase": "login",
                "login_status": "failed",
                "status_code": status,
                "error_code": "login_failed",
            }
        )
        return 3

    if args.interactive:
        emit_message("Auth登录成功，正在准备合成问答...")

    workspace_id = ""
    workspace_status, workspaces = request_json(
        args.base_url,
        "/agentic/workspaces",
        token=token,
        timeout=args.timeout,
    )
    if workspace_status == 200:
        workspace_id = str(
            workspaces.get("preferred_workspace_id")
            or workspaces.get("default_workspace_id")
            or ""
        ).strip()
    emit_json(
        {
            "step": "workspace_select",
            "status_code": workspace_status,
            "workspace_configured": bool(workspace_id),
        }
    )

    question = "opsctl合成验收：请只回复OPSCTL_SMOKE_OK。"
    session_id = f"opsctl-smoke-{secrets.token_hex(8)}"
    status, result = request_json(
        args.base_url,
        "/agentic/runs/sync",
        method="POST",
        token=token,
        workspace_id=workspace_id,
        idempotency_key=f"opsctl-smoke-{secrets.token_hex(16)}",
        payload={
            "request": question,
            "session_id": session_id,
            "agent_mode": "quick",
            "include_trace": False,
        },
        timeout=args.timeout,
    )
    if args.interactive:
        emit_message("合成问题已发送，正在等待回答...")
    response_status = str(result.get("status") or "")
    success = status == 200 and response_status == "success" and bool(result.get("run_id"))
    emit_json(
        {
            "step": "run",
            "request": question,
            "status_code": status,
            "run_status": response_status,
            "ok": success,
        }
    )

    # Best-effort cleanup; the smoke result itself is based on the run status.
    cleanup_status = 0
    if args.interactive:
        emit_message("合成问答完成，正在清理临时会话...")
    if status == 200:
        cleanup_status, _ = request_json(
            args.base_url,
            f"/agentic/sessions/{urllib.parse.quote(session_id, safe='')}",
            method="DELETE",
            token=token,
            workspace_id=workspace_id,
            timeout=args.timeout,
        )
    emit_json(
        {
            "step": "cleanup",
            "session_id": session_id,
            "status_code": cleanup_status,
            "ok": cleanup_status in (0, 200),
        }
    )
    if args.interactive:
        emit_message("临时会话清理完成。")
    output = {
        "ok": success,
        "phase": "chat",
        "login_status": "success",
        "question": question,
        "status_code": status,
        "run_status": response_status,
        "cleanup_status_code": cleanup_status,
        "response": str(result.get("final_answer") or ""),
    }
    if not success:
        error = result.get("error") if isinstance(result.get("error"), dict) else {}
        output["error_code"] = str(
            result.get("error_code")
            or error.get("error_code")
            or "synthetic_chat_failed"
        )
        error_detail = result.get("error") if isinstance(result.get("error"), str) else ""
        output["error_detail"] = str(
            result.get("detail") or error_detail or ""
        )[:240]
    emit_json(output)
    return 0 if success else 4


if __name__ == "__main__":
    sys.exit(main())
