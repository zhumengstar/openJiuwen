# coding: utf-8
"""真实 Uvicorn + HTTP 端到端验证：interrupt → input_required → resume/continue。

启动真实 uvicorn（子进程，独立端口），用 httpx 发真实 HTTP POST 两次：
  1. 首轮：读 SSE 字节，断言出现 interrupt_start（success=True）且内容正确；
  2. 同会话第二轮：读 SSE 字节，断言续接被识别、产出 final_answer_chunk 终答，
     且补充输入与 recovery_point_id 被交回。

验证重点是**原始 SSE 字节 / 事件顺序 / 终答内容 / 媒体类型**，不能只断言 JSON。

用法（在本工程根目录）：
    RUNTIME_ROOT=/path/to/agent-runtime-ext-python \\
      PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests/test_live_http.py
"""

from __future__ import annotations

import json
import logging
import os
import socket
import subprocess
import sys
import time
import uuid
from urllib.parse import urljoin

import httpx

from interactive_agent.service.configuration import (
    AGENT_ID,
    INTERACTION_ID,
    INTERRUPT_CONTENT,
    PROJECT_ID,
    RESUME_SUPPLEMENT,
)

logger = logging.getLogger(__name__)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _parse_sse(body: str) -> list[dict]:
    events: list[dict] = []
    for line in body.splitlines():
        line = line.strip()
        if line.startswith("data:"):
            payload = line[len("data:"):].strip()
            if payload:
                events.append(json.loads(payload))
    return events


def _project_root() -> str:
    tests_dir = os.path.dirname(os.path.abspath(__file__))
    return os.path.dirname(tests_dir)


def _build_env(project_root: str) -> dict:
    env = dict(os.environ)
    extra = []
    extra.append(os.path.join(project_root, "src"))
    if os.environ.get("RUNTIME_ROOT"):
        extra.append(os.environ["RUNTIME_ROOT"])
    if os.environ.get("PYTHONPATH"):
        extra.append(os.environ["PYTHONPATH"])
    env["PYTHONPATH"] = os.pathsep.join(p for p in extra if p)
    return env


def main() -> int:
    port = _free_port()
    conversation_id = f"conv-live-{uuid.uuid4().hex[:12]}"
    path = f"/v1/{PROJECT_ID}/agents/{AGENT_ID}/conversations/{conversation_id}"

    # 用当前解释器起子进程：它已经装好 runtime 与协议依赖，换机器不用改代码
    venv_python = sys.executable
    project_root = _project_root()
    env = _build_env(project_root)

    proc = subprocess.Popen(  # NOSONAR(S4721) 列表传参不经 shell
        [venv_python, "-m", "uvicorn", "interactive_agent.service.rest:app",
         "--host", "127.0.0.1", "--port", str(port), "--log-level", "warning"],
        cwd=project_root,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )

    base = f"http://127.0.0.1:{port}"
    url = base + path
    try:
        # 等待就绪
        deadline = time.time() + 20
        ready = False
        while time.time() < deadline:
            if proc.poll() is not None:
                logger.error("uvicorn exited early: %s", proc.stderr.read().decode())
                return 1
            try:
                httpx.get(urljoin(base + "/", "docs"), timeout=0.5)
                ready = True
                break
            except Exception:
                time.sleep(0.2)
        if not ready:
            logger.error("uvicorn did not become ready in time")
            return 1
        logger.info("[OK] uvicorn ready on %s", base)

        # ---- 第一轮：触发 interrupt ----
        with httpx.stream("POST", url, json={"input": {"query": "帮我查余额"}, "stream": True},
                          timeout=10) as resp:
            assert resp.status_code == 200, f"turn1 status={resp.status_code}"
            assert resp.headers["content-type"].startswith("text/event-stream"), \
                f"turn1 media={resp.headers.get('content-type')}"
            body1 = "".join(resp.iter_text())
        events1 = _parse_sse(body1)
        assert events1, "首轮空流"
        int_frames = [e for e in events1 if e["custom_rsp_data"]["event"] == "interrupt_start"]
        assert int_frames, f"首轮无 interrupt_start 帧: {events1}"
        assert int_frames[0]["success"] is True
        assert int_frames[0]["custom_rsp_data"]["content"] == INTERRUPT_CONTENT
        logger.info("[PASS] 首轮 interrupt_start: content=%r", int_frames[0]['custom_rsp_data']['content'])

        # ---- 第二轮：同会话续接 ----
        with httpx.stream("POST", url, json={"input": {"query": RESUME_SUPPLEMENT}, "stream": True},
                          timeout=10) as resp:
            assert resp.status_code == 200, f"turn2 status={resp.status_code}"
            body2 = "".join(resp.iter_text())
        events2 = _parse_sse(body2)
        final = [e for e in events2 if e["custom_rsp_data"]["event"] == "final_answer_chunk"]
        assert final, f"续接轮无 final_answer_chunk 帧: {events2}"
        content = final[0]["custom_rsp_data"]["content"]
        assert RESUME_SUPPLEMENT in content, f"补充输入未交回: {content!r}"
        assert INTERACTION_ID in content, f"recovery_point_id 未交回: {content!r}"
        logger.info("[PASS] 续接轮 final_answer_chunk: %r", content)

        logger.info("== LIVE HTTP RESULT ==")
        logger.info("media-type      : %s", resp.headers['content-type'])
        logger.info("turn1 events    : %s", [e['custom_rsp_data']['event'] for e in events1])
        logger.info("turn2 events    : %s", [e['custom_rsp_data']['event'] for e in events2])
        logger.info("final answer    : %r", content)
        logger.info("RESULT: PASS")
        return 0
    except AssertionError as exc:
        logger.error("RESULT: FAIL -> %s", exc)
        return 1
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        _out, err = proc.communicate()
        if err:
            logger.warning("---- uvicorn stderr ----\n%s", err.decode())


def test_live_http_interrupt_and_resume() -> None:
    """把真实 Uvicorn/HTTP/SSE 往返纳入工程门禁。"""
    assert main() == 0


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")  # NOSONAR(S4792)
    raise SystemExit(main())
