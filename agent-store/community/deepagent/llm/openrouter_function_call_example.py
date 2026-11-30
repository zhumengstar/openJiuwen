"""OpenRouter function calling 最小示例（OpenAI 兼容接口）。

流程：模型返回 tool_calls → 本地执行工具 → 把结果回填进 messages → 再问模型，
直到模型不再请求工具或达到最大轮数。

运行前准备：
    pip install openai requests
    set OPENROUTER_API_KEY=<your key>        # Windows
    export OPENROUTER_API_KEY=<your key>     # Linux / macOS

可选：
    set OPENROUTER_BASE_URL=https://openrouter.ai/api/v1
"""

from __future__ import annotations

import json
import logging
import os
from typing import Any

import requests
from openai import OpenAI

LOGGER = logging.getLogger(__name__)

MODEL = "google/gemini-2.0-flash-001"
DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
GUTENDEX_URL = "https://gutendex.com/books"
MAX_ITERATIONS = 10


def search_gutenberg_books(search_terms: list[str]) -> list[dict[str, Any]]:
    """按关键词检索 Project Gutenberg 书目，返回精简后的书目列表。"""
    response = requests.get(
        GUTENDEX_URL,
        params={"search": " ".join(search_terms)},
        timeout=10,
    )
    response.raise_for_status()
    return [
        {
            "id": book.get("id"),
            "title": book.get("title"),
            "authors": book.get("authors"),
        }
        for book in response.json().get("results", [])
    ]


TOOLS = [
    {
        "type": "function",
        "function": {
            "name": "search_gutenberg_books",
            "description": (
                "Search for books in the Project Gutenberg library "
                "based on specified search terms"
            ),
            "parameters": {
                "type": "object",
                "properties": {
                    "search_terms": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": (
                            "List of search terms, e.g. ['dickens', 'great'] "
                            "to find books by Dickens with 'great' in the title"
                        ),
                    }
                },
                "required": ["search_terms"],
            },
        },
    }
]

TOOL_MAPPING = {"search_gutenberg_books": search_gutenberg_books}


def build_client() -> OpenAI:
    """按环境变量构造 OpenAI 兼容客户端（指向 OpenRouter）。"""
    api_key = os.getenv("OPENROUTER_API_KEY")
    if not api_key:
        raise RuntimeError("OPENROUTER_API_KEY is not set")
    base_url = os.getenv("OPENROUTER_BASE_URL", DEFAULT_BASE_URL)
    return OpenAI(api_key=api_key, base_url=base_url)


def call_llm(client: OpenAI, messages: list[dict[str, Any]]) -> Any:
    """调用一次模型，并把 assistant 消息回填进 messages。"""
    resp = client.chat.completions.create(model=MODEL, tools=TOOLS, messages=messages)
    messages.append(resp.choices[0].message.model_dump(exclude_none=True))
    return resp


def get_tool_response(response: Any) -> dict[str, Any]:
    """执行模型请求的第一个工具调用，返回可直接 append 的工具消息。

    只提供单个工具时无需判断函数名；多工具场景下应先按
    ``tool_call.function.name`` 分发。
    """
    tool_call = response.choices[0].message.tool_calls[0]
    tool_name = tool_call.function.name
    tool_args = json.loads(tool_call.function.arguments)
    tool_result = TOOL_MAPPING[tool_name](**tool_args)
    return {
        "role": "tool",
        "tool_call_id": tool_call.id,
        "content": json.dumps(tool_result, ensure_ascii=False),
    }


def run_agent(client: OpenAI, prompt: str, max_iterations: int = MAX_ITERATIONS) -> str:
    """跑一轮完整对话，返回模型最终回复文本。"""
    messages: list[dict[str, Any]] = [{"role": "user", "content": prompt}]
    for _ in range(max_iterations):
        resp = call_llm(client, messages)
        if resp.choices[0].message.tool_calls:
            messages.append(get_tool_response(resp))
        else:
            return str(messages[-1]["content"])
    raise RuntimeError(f"max iterations ({max_iterations}) reached without final answer")


def main() -> None:
    """入口：跑一次示例对话并把最终回答打到日志。"""
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    client = build_client()
    answer = run_agent(client, "Find books by Dickens with 'great' in the title")
    LOGGER.info("%s", answer)


if __name__ == "__main__":
    main()
