"""openjiuwen LLM 调用封装层 —— 提供 call_llm / call_llm_structured 简单接口

替代 langchain 的 LLM 对话封装，底层使用 openjiuwen Model.invoke()。
所有方法均为 async，调用方无需再通过 run_in_executor 包装。
"""
import json
import logging
import os
from dataclasses import dataclass
from typing import Type

from pydantic import BaseModel

from openjiuwen.core.foundation.llm.model import Model
from openjiuwen.core.foundation.llm.schema.config import (
    ModelClientConfig,
    ModelRequestConfig,
)
from openjiuwen.core.foundation.tool import ToolInfo

from config import config

logger = logging.getLogger(__name__)


@dataclass
class LLMOptions:
    """LLM 调用可选参数封装"""
    model_name: str = None
    temperature: float = None
    timeout: float = 60.0
    max_retries: int = 0
    max_tokens: int = None
    enable_thinking: bool = False


def _ensure_cert_open_flags() -> None:
    """补齐依赖库读取 CA 文件所需的 Unix 文件打开常量。

    openjiuwen 的 _secure_load_cert 使用 os.O_NOFOLLOW / os.O_CLOEXEC 打开证书文件，
    Windows 不提供这两个常量。补 0 表示“不支持该语义”，
    证书路径本身仍受 SAFE_CERT_DIR 与普通文件校验约束。
    """
    if not hasattr(os, 'O_NOFOLLOW'):
        os.O_NOFOLLOW = 0
    if not hasattr(os, 'O_CLOEXEC'):
        os.O_CLOEXEC = 0


def _resolve_ssl_config():
    """解析 SSL 配置，返回 (verify_ssl, ssl_cert)

    默认启用证书校验：使用 certifi 提供的 CA 证书。
    仅在显式设置 LLM_SSL_VERIFY=0/false/no 时才降级为关闭校验并告警。
    """
    env_val = os.getenv('LLM_SSL_VERIFY', '').strip().lower()

    # 仅在显式关闭时降级，避免静默失去证书校验
    if env_val in ('0', 'false', 'no'):
        logger.warning(
            '[openjiuwen_llm] LLM_SSL_VERIFY 显式关闭，已禁用 SSL 证书校验 — API Key 存在 MITM 风险'
        )
        return False, None

    _ensure_cert_open_flags()

    try:
        import certifi
        cacert = certifi.where()
    except ImportError:
        logger.warning('[openjiuwen_llm] certifi 未安装，SSL 证书校验不可用 — API Key 存在 MITM 风险')
        return False, None

    # openjiuwen 要求 ssl_cert 路径必须在 SAFE_CERT_DIR 目录下
    os.environ.setdefault('SAFE_CERT_DIR', os.path.dirname(cacert))

    # 启动时验证证书确实可加载，避免运行期所有模型调用因证书问题失败
    try:
        from openjiuwen.core.common.security.ssl_utils import SslUtils
        SslUtils.create_strict_ssl_context(cacert)
    except Exception as exc:
        logger.warning(
            '[openjiuwen_llm] SSL 上下文构建失败（%s），已禁用证书校验 — API Key 存在 MITM 风险',
            exc,
        )
        return False, None

    logger.info('[openjiuwen_llm] SSL 证书校验已启用（CA: certifi）')
    return True, cacert


# 模块加载时解析一次 SSL 配置
_SSL_VERIFY, _SSL_CERT = _resolve_ssl_config()


def _is_placeholder(value: str) -> bool:
    """判断配置值是否仍是占位符（空串或 __XXX__ 形式）"""
    text = (value or '').strip()
    return not text or (text.startswith('__') and text.endswith('__'))


def _create_model(
    model_name: str = None,
    temperature: float = None,
    timeout: float = 60.0,
    max_retries: int = 0,
    max_tokens: int = None,
) -> Model:
    """创建 openjiuwen Model 实例

    从全局 config 读取 provider / api_key / api_base / model / temperature 等配置。
    代码内不内置任何厂商 Provider 或服务地址默认值，未配置时直接抛出可读错误。
    """
    provider = config.get('LLM_PROVIDER', '')
    api_base = config.get('LLM_BASE_URL', '')
    if _is_placeholder(provider):
        raise ValueError(
            '未配置 LLM_PROVIDER：请在 .env 填写 openjiuwen ProviderType 支持的协议标识'
        )
    if _is_placeholder(api_base):
        raise ValueError('未配置 OPENAI_BASE_URL：请在 .env 填写模型网关地址')

    client_config = ModelClientConfig(
        client_provider=provider,
        api_key=config.get('LLM_API_KEY', ''),
        api_base=api_base,
        timeout=timeout,
        max_retries=max_retries,
        verify_ssl=_SSL_VERIFY,
        ssl_cert=_SSL_CERT,
    )
    request_config = ModelRequestConfig(
        model_name=model_name or config.get('LLM_MODEL', ''),
        temperature=temperature if temperature is not None else config.get('LLM_TEMPERATURE', 0.3),
        max_tokens=max_tokens,
    )
    return Model(model_client_config=client_config, model_config=request_config)


async def call_llm(
    messages: list[dict],
    options: LLMOptions = None,
) -> str:
    """纯文本 LLM 调用，返回 response.content 字符串

    Args:
        messages: 消息列表，格式 [{"role": "system", "content": "..."}, {"role": "user", "content": "..."}]
        options: LLM 调用可选参数（模型名、温度、超时、重试、token 上限、思考模式）

    Returns:
        LLM 返回的文本内容
    """
    opts = options or LLMOptions()
    model = _create_model(
        model_name=opts.model_name,
        temperature=opts.temperature,
        timeout=opts.timeout,
        max_retries=opts.max_retries,
        max_tokens=opts.max_tokens,
    )
    kwargs = {}
    if not opts.enable_thinking:
        kwargs['extra_body'] = {'enable_thinking': False}

    response = await model.invoke(messages, timeout=opts.timeout, **kwargs)
    return response.content


async def call_llm_structured(
    messages: list[dict],
    output_model: Type[BaseModel],
    options: LLMOptions = None,
) -> BaseModel:
    """结构化 LLM 调用，通过 function calling 返回 Pydantic 实例

    实现：
    1. 将 Pydantic 模型转为 ToolInfo（JSON Schema 作为 parameters）
    2. 通过 kwargs 传 tool_choice 强制工具调用
    3. 解析 AssistantMessage.tool_calls[0].arguments (JSON string) → dict
    4. 构造 Pydantic 实例返回
    5. 若 tool_calls 为空，回退解析 content 中的 JSON

    Args:
        messages: 消息列表
        output_model: Pydantic 模型类，定义期望的输出结构
        options: LLM 调用可选参数（模型名、温度、超时、重试、token 上限、思考模式）

    Returns:
        output_model 的实例

    Raises:
        ValueError: 当无法从响应中解析出结构化数据时
    """
    opts = options or LLMOptions()
    model = _create_model(
        model_name=opts.model_name,
        temperature=opts.temperature,
        timeout=opts.timeout,
        max_retries=opts.max_retries,
        max_tokens=opts.max_tokens,
    )

    # 将 Pydantic 模型转为 JSON Schema dict（避免 openjiuwen 对 Pydantic 类的处理问题）
    schema = output_model.model_json_schema()

    tool = ToolInfo(
        name='output',
        description='Output the result in structured format',
        parameters=schema,
    )

    kwargs = {
        'tools': [tool],
        'tool_choice': {'type': 'function', 'function': {'name': 'output'}}
    }
    if not opts.enable_thinking:
        kwargs['extra_body'] = {'enable_thinking': False}

    response = await model.invoke(messages, timeout=opts.timeout, **kwargs)

    # 优先从 tool_calls 解析
    if response.tool_calls:
        args_str = response.tool_calls[0].arguments
        try:
            data = json.loads(args_str)
            return output_model(**data)
        except (TypeError, ValueError) as e:
            logger.warning(f'[openjiuwen_llm] tool_calls 解析失败: {e}，尝试从 content 回退')

    # 回退：从 content 中解析 JSON
    content = response.content or ''
    if isinstance(content, list):
        # content 可能是 list[Union[str, dict]]，取第一段文本
        content = next((c for c in content if isinstance(c, str)), '')

    # 尝试提取 ```json ... ``` 代码块
    import re
    json_match = re.search(r'```json\n(.*?)```', content, re.DOTALL)
    if json_match:
        content = json_match.group(1).strip()
    else:
        # 尝试找到第一个 { 到最后一个 } 的范围
        first_brace = content.find('{')
        last_brace = content.rfind('}')
        if first_brace != -1 and last_brace != -1 and last_brace > first_brace:
            content = content[first_brace:last_brace + 1]

    try:
        data = json.loads(content)
        return output_model(**data)
    except (TypeError, ValueError) as e:
        raise ValueError(
            f'无法从 LLM 响应中解析结构化数据: {e}. '
            f'content={response.content[:200] if response.content else "(空)"}, '
            f'tool_calls={response.tool_calls}'
        ) from e
