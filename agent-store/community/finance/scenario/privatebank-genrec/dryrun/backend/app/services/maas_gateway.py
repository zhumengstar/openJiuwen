"""MaaS 网关：封装 MaaS API 调用 + deadline 超时预算 + 重试 + 规则引擎降级。
MAAS_MODE=mock 时使用规则引擎降级（无需 API Key）。
超时预算设计（与架构文档 5.3.1 对齐）：
  - connect_timeout = 1s
  - 单次读超时 = maas_read_timeout（默认 10s，硅基流动）
  - 最多重试 1 次
  - 全局 deadline = maas_deadline_seconds（默认 20s，硅基流动）
"""
import json
import time
import logging
from dataclasses import dataclass, field
from typing import Optional, Callable, Awaitable
import httpx
from openai import AsyncOpenAI
from app.config import settings
from app.services.fallback_engine import fallback_recommend
from app.services.result_parser import parse_recommend_result, normalize_recs

logger = logging.getLogger('genrec.maas')

CONNECT_TIMEOUT = 1.0
MAX_ATTEMPTS = 2
# 单轮 function calling 最多允许的工具调用数（防止 LLM 一次调用过多导致超时）
MAX_TOOL_CALLS = 6
# 工具对话轮次上限（search → lookup → 最终，一般 2-3 轮即可）
MAX_TOOL_ROUNDS = 4


@dataclass
class ChatContext:
    """推荐上下文：候选产品、客户画像、行为、指令与候选数量。"""
    candidates: list = field(default_factory=list)
    profile: dict = field(default_factory=dict)
    behaviors: list = field(default_factory=list)
    instruction: str = ''
    top_k: int = 5


@dataclass
class ChatResult:
    """MaaS 推荐结果：推荐列表 + 来源/耗时/降级标记 + 原始报文与对话流。"""
    recommendations: list
    source: str
    latency_ms: int
    fallback: bool
    raw_response: str = ''
    trace: list = field(default_factory=list)


class MaasGateway:
    def __init__(self):
        self.client: Optional[AsyncOpenAI] = None
        if settings.maas_mode == 'real' and settings.dashscope_api_key:
            self.client = AsyncOpenAI(
                api_key=settings.dashscope_api_key,
                base_url=settings.maas_api_base,
                max_retries=0,  # 禁用 SDK 内部重试，由本类 deadline 循环统一控制
            )

    async def chat(self, messages: list, context: ChatContext,
                   tools: Optional[list] = None,
                   tool_executor: Optional[Callable[[str, dict], Awaitable[str]]] = None,
                   normalize_fn: Optional[Callable[[list], list]] = None) -> ChatResult:
        """纯 RAG 模式：多轮 function calling 循环（search → lookup → 最终推荐）。

        Args:
            tools: OpenAI 兼容工具定义列表；为 None 时不传 tools（直接输出）。
            tool_executor: 异步函数 (tool_name, args_dict) -> 工具返回文本。
            normalize_fn: 归一化函数 (parsed_list) -> 规范化推荐列表；
                          缺省时按 candidates 构建 sid→产品映射归一化。

        Returns:
            (result_list, source, latency_ms, fallback, raw_response, trace)
            trace: 完整对话流（含多轮工具调用），用于前端"原始报文"展示
        """
        start = time.time()
        source = 'maas'
        fallback = False
        trace: list = []

        # Mock 模式
        if settings.maas_mode == 'mock' or not self.client:
            logger.info('MaaS mock mode: using fallback engine')
            result = fallback_recommend(context.candidates, context.profile,
                                        context.behaviors, context.top_k, context.instruction)
            return ChatResult(result, 'mock', int((time.time() - start) * 1000), True, '', trace)

        deadline = settings.maas_deadline_seconds
        read_timeout = settings.maas_read_timeout

        # 初始消息（系统提示词 + 用户消息）纳入对话流 trace，构成完整链路起点
        for m in messages:
            trace.append(dict(m))

        # Real 模式：deadline 约束下的重试循环
        for attempt in range(MAX_ATTEMPTS):
            elapsed = time.time() - start
            remaining = deadline - elapsed

            # 剩余时间不足以完成一次有意义的请求
            if remaining <= CONNECT_TIMEOUT + 1:
                logger.warning(f'Deadline {deadline}s approaching, stopping retry (elapsed={elapsed:.1f}s)')
                break

            try:
                active_messages = list(messages)
                tool_rounds = 0
                raw = ''

                # ---- 多轮工具对话：LLM 调用工具 → 执行 → 结果回传 → 循环至不再调用 ----
                while True:
                    remaining_now = deadline - (time.time() - start)
                    if remaining_now <= CONNECT_TIMEOUT + 2:
                        logger.warning(f'Remaining time {remaining_now:.1f}s too short, stopping tool loop')
                        break
                    call_timeout = min(read_timeout, remaining_now)

                    # 工具轮次用尽后不再下发 tools，强制 LLM 输出最终内容
                    use_tools = tools if tool_rounds < MAX_TOOL_ROUNDS else None
                    kwargs = dict(
                        model=settings.maas_model,
                        messages=active_messages,
                        temperature=0.3,
                        max_tokens=4096,
                        timeout=httpx.Timeout(call_timeout, connect=CONNECT_TIMEOUT),
                    )
                    if settings.maas_thinking:
                        kwargs['extra_body'] = {'thinking': {'type': settings.maas_thinking}}
                    if use_tools:
                        kwargs['tools'] = use_tools
                        kwargs['tool_choice'] = 'auto'
                    resp = await self.client.chat.completions.create(**kwargs)
                    msg = resp.choices[0].message

                    tool_calls = getattr(msg, 'tool_calls', None)
                    if tool_calls and tool_executor and use_tools:
                        # 序列化工具调用并记录 trace
                        tc_list = [{
                            'id': tc.id, 'type': 'function',
                            'function': {'name': tc.function.name,
                                         'arguments': tc.function.arguments},
                        } for tc in tool_calls]
                        trace.append({'role': 'assistant', 'content': msg.content or '',
                                      'tool_calls': tc_list})
                        active_messages = active_messages + [
                            {'role': 'assistant', 'content': msg.content or '',
                             'tool_calls': tc_list}]

                        # 执行本批工具调用
                        executed = 0
                        for tc in tool_calls[:MAX_TOOL_CALLS]:
                            executed += 1
                            try:
                                args = json.loads(tc.function.arguments or '{}')
                                result_text = await tool_executor(tc.function.name, args)
                                tool_msg = {'role': 'tool', 'tool_call_id': tc.id,
                                            'content': result_text or '（空）'}
                            except Exception as e:
                                logger.warning(f'tool_call {tc.id} ({tc.function.name}) failed: '
                                               f'{type(e).__name__}: {str(e)[:100]}')
                                tool_msg = {'role': 'tool', 'tool_call_id': tc.id,
                                            'content': f'工具执行失败：{str(e)[:120]}'}
                            trace.append(tool_msg)
                            active_messages = active_messages + [tool_msg]

                        if executed == 0:
                            # 有 tool_calls 声明但无法执行 → 取 content
                            raw = msg.content or ''
                            trace.append({'role': 'assistant', 'content': raw})
                            break
                        tool_rounds += 1
                        continue  # 进入下一轮：带结果继续让 LLM 决策
                    else:
                        # 无工具调用（或达到轮次上限）→ 最终内容
                        raw = msg.content or ''
                        trace.append({'role': 'assistant', 'content': raw})
                        break

                parsed = parse_recommend_result(raw)
                if parsed is not None:
                    if parsed:
                        if normalize_fn is not None:
                            result = normalize_fn(parsed)
                        elif isinstance(context.candidates, dict):
                            result = normalize_recs(parsed, context.candidates)
                        else:
                            cand_map = {c['sid']: c for c in (context.candidates or []) if c.get('sid')}
                            result = normalize_recs(parsed, cand_map)
                        if result:
                            return ChatResult(result, source, int((time.time() - start) * 1000), False, raw, trace)
                        logger.warning(f'Attempt {attempt+1}: normalized empty (LLM sid mismatch)')
                    else:
                        # LLM 明确输出空数组 → 无合适产品，直接返回空结果，不走降级
                        logger.info('LLM returned empty array (no suitable product)')
                        return ChatResult([], source, int((time.time() - start) * 1000), False, raw, trace)
                else:
                    logger.warning(f'Attempt {attempt+1}: parse failed, raw len={len(raw)}')
            except Exception as e:
                logger.warning(f'Attempt {attempt+1} failed: {type(e).__name__}: {str(e)[:120]}')

        # deadline 耗尽或全部尝试失败 → 降级兜底
        result = fallback_recommend(context.candidates, context.profile,
                                    context.behaviors, context.top_k, context.instruction)
        return ChatResult(result, source + '_fallback', int((time.time() - start) * 1000), True, '', trace)

    async def chat_raw(self, messages: list, max_tokens: int = 2048,
                       model: Optional[str] = None) -> str:
        """返回 LLM 原始输出文本（不做解析），同 chat() 一样支持 mock/real/fallback。

        Args:
            model: 指定模型名（如报告专用模型），默认用 settings.maas_model
        """
        mock_report_json = json.dumps({
            "allocation_plan": {
                "risk_profile": "C3适配",
                "strategic": [
                    {"asset_class": "现金管理", "target": 10, "range": "5-15%", "tool": "货币基金"},
                    {"asset_class": "固定收益", "target": 30, "range": "25-40%", "tool": "纯债基金"},
                    {"asset_class": "权益类", "target": 35, "range": "25-45%", "tool": "指数增强"},
                    {"asset_class": "另类/保障", "target": 15, "range": "10-20%", "tool": "增额寿险"},
                    {"asset_class": "跨境配置", "target": 10, "range": "5-15%", "tool": "QDII"},
                ],
            },
            "risk_assessment": {
                "expected_return": 7.8, "max_drawdown": -8.0,
                "suitability": "C3适配", "advice": "建议每季度检视一次配置比例",
            },
        }, ensure_ascii=False)

        if settings.maas_mode == 'mock' or not self.client:
            logger.info('MaaS chat_raw mock mode')
            return mock_report_json

        deadline = settings.maas_deadline_seconds
        read_timeout = settings.maas_read_timeout
        start = time.time()

        for attempt in range(MAX_ATTEMPTS):
            elapsed = time.time() - start
            remaining = deadline - elapsed
            if remaining <= CONNECT_TIMEOUT + 1:
                break
            attempt_timeout = min(read_timeout, remaining)
            try:
                extra_body = {}
                if settings.maas_thinking:
                    extra_body = {'thinking': {'type': settings.maas_thinking}}
                resp = await self.client.chat.completions.create(
                    model=model or settings.maas_model, messages=messages,
                    temperature=0.3, max_tokens=max_tokens,
                    extra_body=extra_body or None,
                    timeout=httpx.Timeout(attempt_timeout, connect=CONNECT_TIMEOUT),
                )
                return resp.choices[0].message.content or ''
            except Exception as e:
                logger.warning(f'chat_raw attempt {attempt+1} failed: {type(e).__name__} {str(e)[:100]}')

        return mock_report_json

maas_gateway = MaasGateway()