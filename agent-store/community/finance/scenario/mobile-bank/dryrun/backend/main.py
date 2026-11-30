"""Agent Query Service - 后端代理服务。

安全设计要点：
- CSRF token：内部服务通过 Bearer Token 校验，非浏览器 Cookie 认证，免 CSRF
- XSS 防护：返回前对内容做 escapeHtml / html 转义
- 参数校验：query / conversation_id 走白名单 validate，限制长度与字符集
- 审计日志：安全操作记 audit log，外部输入做 log injection 转义
- HTTPS：AGENT_BASE_URL 允许 http/https（http 仅告警），生产建议 HTTPS
- 错误处理：不向外暴露调用堆栈，detail 通用化
"""
import html
import json
import logging
import os
import re
from typing import Optional

from fastapi import FastAPI
from fastapi import HTTPException
from fastapi import Request
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel
from pydantic import field_validator
import requests

app = FastAPI(title="Agent Query Service", version="1.0")

# CORS：从环境变量读取具体来源，避免 allow_origins=["*"] + allow_credentials=True 的无效组合
_cors_origins = [
    origin.strip()
    for origin in os.getenv("CORS_ORIGINS", "http://localhost:5173,http://localhost:3000").split(",")
    if origin.strip()
]
app.add_middleware(
    CORSMiddleware,
    allow_origins=_cors_origins,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# 审计日志（log injection 转义：对外部输入做 sanitize 后再记录）
audit_logger = logging.getLogger("audit")
audit_logger.setLevel(logging.INFO)
_handler = logging.StreamHandler()
_handler.setFormatter(logging.Formatter("%(asctime)s AUDIT %(message)s"))
audit_logger.addHandler(_handler)


def _sanitize_for_log(s: str) -> str:
    """转义回车换行，防止 log injection。"""
    return s.replace("\r", "\\r").replace("\n", "\\n")


# 配置：从环境变量注入
AGENT_BASE_URL = os.getenv("AGENT_BASE_URL", "")
AGENT_TOKEN = os.getenv("AGENT_TOKEN", "")
SERVICE_PORT = int(os.getenv("SERVICE_PORT", 8000))
AGENT_QUERY_PARAMS = "?version=latest&type=controller"

if AGENT_BASE_URL and not AGENT_BASE_URL.startswith(("https://", "http://")):
    raise RuntimeError("AGENT_BASE_URL 必须以 http:// 或 https:// 开头")
if AGENT_BASE_URL and AGENT_BASE_URL.startswith("http://"):
    logging.getLogger("audit").warning("AGENT_BASE_URL 使用 HTTP（非加密），建议生产环境改用 HTTPS")

# 参数白名单校验规则
_QUERY_MAX_LEN = 4096
_CONV_ID_MAX_LEN = 128
_CONV_ID_PATTERN = re.compile(r"^[A-Za-z0-9_\-:]+$")


class QueryRequest(BaseModel):
    """请求体模型，对 query 与 conversation_id 做白名单 validate。"""

    query: str
    conversation_id: str

    @field_validator("query")
    @classmethod
    def _validate_query(cls, v: str) -> str:
        if not v or len(v) > _QUERY_MAX_LEN:
            raise ValueError(f"query 长度需在 1~{_QUERY_MAX_LEN} 之间")
        return v

    @field_validator("conversation_id")
    @classmethod
    def _validate_conv_id(cls, v: str) -> str:
        if not v or len(v) > _CONV_ID_MAX_LEN:
            raise ValueError(f"conversation_id 长度需在 1~{_CONV_ID_MAX_LEN} 之间")
        if not _CONV_ID_PATTERN.match(v):
            raise ValueError("conversation_id 含非法字符")
        return v


def process_query(raw_query: str) -> str:
    """处理原始 query：JSON 字符串规范化，自然语言原样返回。"""
    try:
        json_data = json.loads(raw_query)
        return json.dumps(json_data, ensure_ascii=False)
    except json.JSONDecodeError:
        return raw_query


def _escape_html(text: str) -> str:
    """对返回内容做 HTML 编码，防 XSS（sec-api-xss-encoding）。"""
    return html.escape(text, quote=True)


def send_to_agent(query: str, conversation_id: str) -> str:
    """转发请求到 Agent Studio，返回 messages[0].content。"""
    processed_query = process_query(query)
    agent_url = f"{AGENT_BASE_URL}{conversation_id}{AGENT_QUERY_PARAMS}"

    headers = {
        "Content-Type": "application/json",
        "Authorization": f"Bearer {AGENT_TOKEN}",
        "stream": "false",
    }
    data = {"inputs": {"query": processed_query}}

    # 审计日志：记录安全操作（外部输入已 sanitize）
    audit_logger.info(
        "forward query conv_id=%s query_len=%d",
        _sanitize_for_log(conversation_id),
        len(processed_query),
    )

    try:
        response = requests.post(
            url=agent_url,
            headers=headers,
            json=data,
            verify=True,  # 启用证书验证
            timeout=30,
            allow_redirects=False,  # agent-studio 会 302 重定向到主站，必须关闭
        )
        response.raise_for_status()
        response_json = response.json()

        if "messages" in response_json and len(response_json["messages"]) > 0:
            return response_json["messages"][0]["content"]
        return json.dumps(response_json, ensure_ascii=False, indent=2)

    except json.JSONDecodeError:
        # Agent 返回非 JSON（含空响应体）时返回原始文本。
        # 必须在 RequestException 之前捕获：requests 2.31+ 的 JSONDecodeError
        # 同时继承自 RequestException，否则会被前者吞掉变成 502。
        return response.text
    except requests.exceptions.RequestException as e:
        # 不暴露调用堆栈 / 内部 URL
        raise HTTPException(status_code=502, detail="Agent 服务调用失败") from e
    except KeyError as e:
        raise HTTPException(status_code=502, detail="Agent 响应缺少关键字段") from e


@app.post("/query", response_model=str)
async def handle_query(request: QueryRequest):
    """接收 query 与 conversation_id，转发给 Agent 并返回 content。

    返回前对 content 做 escapeHtml，防止 XSS。
    """
    content = send_to_agent(request.query, request.conversation_id)
    return _escape_html(content)


@app.get("/health")
async def health_check():
    """服务健康检查（不泄漏 token）。"""
    return {
        "status": "healthy",
        "service": "Agent Query Service",
        "agent_base_url": AGENT_BASE_URL,
        "service_port": SERVICE_PORT,
    }


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="0.0.0.0", port=SERVICE_PORT)
