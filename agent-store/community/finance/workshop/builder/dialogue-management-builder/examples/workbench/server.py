"""可解释外呼仿真工作台（FEAT-005）：stdlib HTTP 服务。

组合 FEAT-001~004 公开接口：会话创建（绑定流程版本与 Manifest）、逐轮决策
（FEAT-004 decide_with_latency）、场景库播放、实时日志与会话级指标。
会话为进程内存态（概念机）；载荷全部来自结构化记录（public-safe）。

启动：python examples/workbench/server.py [port]（默认 8810）
"""

from __future__ import annotations

import json
import logging
import os
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

_SCRIPT_ROOT = Path(__file__).resolve().parent
_BUILDER_ROOT = _SCRIPT_ROOT.parents[1]

from dialogue_management_builder.errors import DialogueGovernanceError  # noqa: E402
from dialogue_management_builder.intent_system import (  # noqa: E402
    IntentSystemConfig,
    load_intent_system,
)
from dialogue_management_builder.interruption import load_global_events  # noqa: E402
from dialogue_management_builder.latency import (  # noqa: E402
    LatencyRecord,
    load_latency_config,
    summarize,
)
from dialogue_management_builder.latency_decision import (  # noqa: E402
    decide_with_latency,
)
from dialogue_management_builder.memory import RunMemory  # noqa: E402
from dialogue_management_builder.models import CallFlow  # noqa: E402
from dialogue_management_builder.release import RunManager  # noqa: E402
from dialogue_management_builder.store import VersionedStore  # noqa: E402

PORT_DEFAULT = 8810
MAX_REQUEST_BYTES = 64 * 1024
SAMPLE_DIR = _BUILDER_ROOT / "data" / "sample"
INDEX_PATH = _SCRIPT_ROOT / "index.html"
DUAL_PROJECTION = None
DUAL_LOCK = threading.Lock()


def dual_projection():
    """旧入口不初始化新会话库或 SDK；只有 v2 请求进行显式装配。"""
    global DUAL_PROJECTION
    with DUAL_LOCK:
        if DUAL_PROJECTION is None:
            import tempfile
            from dialogue_management_builder.model_port import ChatModel
            from dialogue_management_builder.scenario_loader import load_scenarios
            from dialogue_management_builder.session_service import SessionService
            from dialogue_management_builder.session_store import SessionStore
            from dialogue_management_builder.web_projection import WebProjection

            state_dir = Path(
                os.environ.get(
                    "DIALOGUE_STATE_DIR",
                    str(Path(tempfile.gettempdir()) / "dialogue-studio"),
                )
            )
            model = ChatModel.from_environment()
            DUAL_PROJECTION = WebProjection(
                SessionService(
                    SessionStore(state_dir / "sessions.sqlite3"),
                    load_scenarios(),
                    model,
                )
            )
        return DUAL_PROJECTION


SCENARIOS = {
    "complete": {
        "title": "完整外呼（明确→模糊→结束）",
        "turns": [
            "我周五之前把这个钱还上",
            "我最近没钱，这事再说吧",
            "嘟嘟嘟嘟嘟",
            "嗯嗯嗯嗯嗯",
        ],
    },
    "complaint": {
        "title": "投诉中断",
        "turns": ["我要投诉你们的催收方式", "你们烦死了"],
    },
    "voicemail": {"title": "语音信箱", "turns": ["您好，现在无法接听您的电话"]},
    "wrong_number": {"title": "号码错误", "turns": ["你打错了"]},
    "id_unconfirmed": {
        "title": "身份无法确认",
        "turns": ["我不知道你说什么，没有这回事"],
    },
}


def build_runtime() -> dict:
    """装配 FEAT-001~004 公开接口（进程内单例）。

    种子资产从 data/sample 复制到运行态临时目录——会话绑定写入
    manifests.json 不污染受版本控制的源码目录（R2 评审 Minor）。
    """
    import shutil
    import tempfile

    runtime_root = Path(tempfile.mkdtemp(prefix="dialogue-workbench-store-"))
    for filename in (
        "clusters.json",
        "templates.json",
        "scripts.json",
        "voices.json",
        "nodes.json",
        "flows.json",
    ):
        shutil.copy(SAMPLE_DIR / filename, runtime_root / filename)
    store = VersionedStore(runtime_root)
    for kind, filename in {
        "cluster": "clusters.json",
        "template": "templates.json",
        "script": "scripts.json",
        "voice": "voices.json",
        "node": "nodes.json",
        "flow": "flows.json",
    }.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    engine = load_intent_system(SAMPLE_DIR / "intents.json")
    return {
        "store": store,
        "manager": RunManager(store),
        "engine": engine,
        "intent_config": IntentSystemConfig.model_validate(engine.config.model_dump()),
        "interrupts": load_global_events(SAMPLE_DIR / "global_events.json"),
        "latency_config": load_latency_config(SAMPLE_DIR / "latency_config.json"),
    }


RUNTIME = build_runtime()
SESSIONS: dict[str, dict] = {}
SESSION_LOCK = threading.Lock()
SESSION_SEQ = {"n": 0}


class SessionState:
    """一次仿真会话的内存状态（绑定/记忆/回合/日志）。"""

    def __init__(self, session_id: str, flow_id: str) -> None:
        store: VersionedStore = RUNTIME["store"]
        version = store.latest_version("flow", flow_id)
        self.session_id = session_id
        self.flow_id = flow_id
        self.flow_version = version
        self.flow = CallFlow.model_validate(store.get("flow", flow_id, version))
        self.binding = RUNTIME["manager"].bind(session_id, self.flow)
        self.memory = RunMemory()
        self.manifest_sha = self.binding.manifest.content_sha256
        self.turns: list[dict] = []
        self.latency: list[LatencyRecord] = []
        self.degraded: list[bool] = []
        self.log: list[str] = []
        self.log.append(
            f"会话创建：绑定流程 {flow_id} v{version}"
            f"（Manifest {self.manifest_sha[:12]}…）"
        )


def create_session(flow_id: str) -> dict:
    with SESSION_LOCK:
        SESSION_SEQ["n"] += 1
        session_id = f"session-{SESSION_SEQ['n']:03d}"
    state = SessionState(session_id, flow_id)
    with SESSION_LOCK:
        SESSIONS[session_id] = state
    state.log.append(
        f"会话创建：绑定流程 {flow_id} v{state.flow_version}"
        f"（Manifest {state.manifest_sha[:12]}…）"
    )
    return {
        "session_id": session_id,
        "flow_id": flow_id,
        "flow_version": state.flow_version,
        "manifest_sha": state.manifest_sha,
    }


def get_state(session_id: str) -> SessionState | None:
    return SESSIONS.get(session_id)


# 受控变量默认值（合成样例）：模板话术渲染所需的全部声明变量。
DEFAULT_VARIABLES = {
    "customer_name": "客户甲",
    "due_amount": 1200,
    "due_date": "2026-09-20",
    "callback_hours": 4,
}


def run_turn(state: SessionState, utterance: str) -> dict:
    record = decide_with_latency(
        RUNTIME["manager"],
        RUNTIME["interrupts"],
        RUNTIME["engine"],
        RUNTIME["intent_config"],
        RUNTIME["latency_config"],
        state.memory,
        state.binding,
        state.flow.entry_stage,
        utterance,
        variables=dict(DEFAULT_VARIABLES),
    )
    payload = _turn_payload(state, record)
    state.turns.append(payload)
    state.log.append(
        f"[轮 {payload['turn_no']}] 通道={payload['channel']} "
        f"动作={payload['action']} 话术={(payload['chosen_script_ref'] or {}).get('asset_id', '—')} "
        f"门禁={payload['gate_outcome']}"
    )
    return payload


def session_metrics(state: SessionState) -> dict:
    return summarize(state.latency, state.degraded).model_dump()


def session_snapshot(state: SessionState) -> dict:
    return {
        "session_id": state.session_id,
        "turns": state.turns,
        "metrics": session_metrics(state),
        "log": list(state.log),
    }


def _turn_payload(state: SessionState, record) -> dict:
    dump = record.model_dump()
    gate = dump["gate"]
    gate_record = gate.get("record") or {}
    latency_record = LatencyRecord(
        channel=dump["channel"],
        phases=dict(dump["latency"]["phases"]),
        total_ms=dump["latency"]["total_ms"],
        budget_ms=dump["latency"]["budget_ms"],
        exceeded=dump["latency"]["exceeded"],
    )
    state.latency.append(latency_record)
    state.degraded.append(dump["degraded"])
    candidates_intent = RUNTIME["engine"].evaluate(dump["utterance"])
    return {
        "turn_no": len(state.turns) + 1,
        "stage": dump["stage"],
        "utterance": dump["utterance"],
        "channel": dump["channel"],
        "candidates_intent": candidates_intent,
        "action": dump["action"],
        "winner_intent": dump["winner_intent"],
        "ignored_intents": dump["ignored_intents"],
        "unmatched": dump["unmatched"],
        "multi_intent": dump["multi_intent"],
        "candidates": dump["candidates"],
        "chosen_script_ref": dump["chosen_script_ref"],
        "degraded": dump["degraded"],
        "degrade_reason": dump["degrade_reason"],
        "event": dump.get("event"),
        "interrupted": dump.get("interrupted"),
        "gate_outcome": gate["outcome"],
        "gate_denial": gate.get("denial"),
        "versions": {
            "flow": f"{gate_record.get('flow_id')} v{gate_record.get('flow_version')}",
            "node": f"{gate_record.get('node_id')} v{gate_record.get('node_version')}",
            "script": f"{gate_record.get('script_id')} v{gate_record.get('script_version')}",
            "voice": f"{gate_record.get('voice_id')} v{gate_record.get('voice_version')}",
        },
        "rendered_text": gate_record.get("rendered_text", ""),
        "latency": dump["latency"],
    }


# -- HTTP 服务 ----------------------------------------------------------------


class WorkbenchHandler(BaseHTTPRequestHandler):
    """Serve the local simulation workbench API and page."""

    def _send(self, payload, status=200) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _send_page(self) -> None:
        body = INDEX_PATH.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _is_local_request(self) -> bool:
        port = self.server.server_address[1]
        host = self.headers.get("Host", "").lower()
        allowed_hosts = {f"127.0.0.1:{port}", f"localhost:{port}"}
        if port == 80:
            allowed_hosts.update({"127.0.0.1", "localhost"})
        if host not in allowed_hosts:
            return False
        origin = self.headers.get("Origin")
        return origin is None or origin.lower() == f"http://{host}"

    def handle_get(self) -> None:
        if not self._is_local_request():
            self._send({"_code": 403, "error": "仅允许本机同源访问"}, 403)
            return
        if self.path in (
            "/dual-mode",
            "/dual-mode/",
            "/dual-mode.css",
            "/dual-mode.js",
        ) or (self.path == "/" and os.environ.get("DIALOGUE_DUAL_MODE") == "1"):
            filename = (
                "dual-mode.css"
                if self.path.endswith(".css")
                else "dual-mode.js"
                if self.path.endswith(".js")
                else "dual-mode.html"
            )
            kind = (
                "text/css"
                if filename.endswith(".css")
                else "text/javascript"
                if filename.endswith(".js")
                else "text/html"
            )
            body = (_SCRIPT_ROOT / filename).read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", kind + "; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/api/v2/"):
            self._dual_request("GET", {})
            return
        if self.path in ("/", "/index.html"):
            self._send_page()
            return
        if self.path == "/api/scenarios":
            self._send(
                {
                    "scenarios": [
                        {"id": sid, "title": meta["title"], "turns": meta["turns"]}
                        for sid, meta in SCENARIOS.items()
                    ]
                }
            )
            return
        parts = self.path.strip("/").split("/")
        if len(parts) == 3 and parts[:2] == ["api", "session"]:
            state = SESSIONS.get(parts[2])
            if state is None:
                self._send({"_code": 404, "error": "会话不存在"}, 404)
                return
            self._send(session_snapshot(state))
            return
        if len(parts) == 4 and parts[:2] == ["api", "session"] and parts[3] == "log":
            state = SESSIONS.get(parts[2])
            if state is None:
                self._send({"_code": 404, "error": "会话不存在"}, 404)
                return
            self._send({"lines": list(state.log)})
            return
        self._send({"_code": 404, "error": "未知路径"}, 404)

    def handle_post(self) -> None:
        if not self._is_local_request():
            self._send({"_code": 403, "error": "仅允许本机同源访问"}, 403)
            return
        if self.headers.get("Transfer-Encoding"):
            self._send({"_code": 400, "error": "不支持分块请求"}, 400)
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            self._send({"_code": 400, "error": "请求长度无效"}, 400)
            return
        if length < 0 or length > MAX_REQUEST_BYTES:
            self._send({"_code": 413, "error": "请求长度超出限制"}, 413)
            return
        try:
            body = json.loads(self.rfile.read(length) or b"{}")
        except (json.JSONDecodeError, UnicodeDecodeError):
            self._send({"_code": 400, "error": "非法 JSON"}, 400)
            return
        if not isinstance(body, dict):
            self._send({"_code": 400, "error": "请求必须是 JSON 对象"}, 400)
            return
        if self.path.startswith("/api/v2/"):
            self._dual_request("POST", body)
            return
        parts = self.path.strip("/").split("/")
        if parts == ["api", "session"]:
            flow_id = str(body.get("flow_id") or "FL-COLLECT")
            try:
                self._send(create_session(flow_id))
            except DialogueGovernanceError as exc:
                # 失败关闭语义（如 UNKNOWN_REF）：以结构化错误返回，不打穿连接。
                self._send({"_code": 404, "error": exc.message, "code": exc.code}, 404)
            return
        if len(parts) == 4 and parts[:2] == ["api", "session"]:
            state = SESSIONS.get(parts[2])
            if state is None:
                self._send({"_code": 404, "error": "会话不存在"}, 404)
                return
            if parts[3] == "turn":
                utterance = str(body.get("utterance") or "").strip()
                if not utterance:
                    self._send({"_code": 400, "error": "utterance 不能为空"}, 400)
                    return
                payload = run_turn(state, utterance)
                self._send({"turn": payload, "metrics": session_metrics(state)})
                return
            if parts[3] == "scenario":
                meta = SCENARIOS.get(str(body.get("scenario") or ""))
                if meta is None:
                    self._send({"_code": 400, "error": "未知场景"}, 400)
                    return
                turns = [run_turn(state, utterance) for utterance in meta["turns"]]
                self._send({"turns": turns, "metrics": session_metrics(state)})
                return
        self._send({"_code": 404, "error": "未知路径"}, 404)

    def _dual_request(self, method: str, body: dict) -> None:
        from pydantic import ValidationError
        from dialogue_management_builder.session_models import SessionConflict

        parts = self.path.strip("/").split("/")
        try:
            projection = dual_projection()
            if method == "GET" and parts == ["api", "v2", "scenarios"]:
                self._send(projection.scenarios())
            elif parts == ["api", "v2", "sessions"]:
                self._send(
                    projection.sessions()
                    if method == "GET"
                    else projection.create(body)
                )
            elif (
                method == "GET"
                and len(parts) == 4
                and parts[:3] == ["api", "v2", "sessions"]
            ):
                self._send(projection.get(parts[3]))
            elif (
                method == "POST"
                and len(parts) == 5
                and parts[:3] == ["api", "v2", "sessions"]
            ):
                if parts[4] != "turns":
                    self._send({"error": "unknown-v2-route"}, 404)
                    return
                self._send(projection.turn(parts[3], body))
            else:
                self._send({"error": "unknown-v2-route"}, 404)
        except KeyError:
            self._send({"error": "session-or-scenario-not-found"}, 404)
        except SessionConflict as exc:
            self._send({"error": str(exc)}, 409)
        except ValidationError:
            self._send({"error": "invalid-v2-request"}, 422)
        except ValueError:
            self._send({"error": "invalid-v2-configuration-or-request"}, 422)
        except Exception:
            self._send({"error": "v2-service-unavailable"}, 503)

    # BaseHTTPRequestHandler dispatches HTTP methods using these names.
    do_GET = handle_get
    do_POST = handle_post

    def log_message(self, fmt, *args) -> None:  # 概念机安静模式
        return


def main() -> int:
    port = PORT_DEFAULT
    if len(sys.argv) > 1:
        port = int(sys.argv[1])
    if os.environ.get("DIALOGUE_DUAL_MODE") == "1":
        from dialogue_management_builder.dialogue_workflow import run_dialogue_workflow

        run_dialogue_workflow(
            [("runtime_ready", lambda state: state)], {"nodes": [], "timings": []}
        )
        logging.getLogger(__name__).info("openJiuwen 工作流运行时预热完成")
    server = ThreadingHTTPServer(("127.0.0.1", port), WorkbenchHandler)
    logging.getLogger(__name__).info("工作台：http://127.0.0.1:%s", port)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    raise SystemExit(main())
