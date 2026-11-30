"""openjiuwen PregelGraph 深度研究工作流 —— 问题链的核心编排引擎

工作流图示：
  START → decompose → [搜索子问题] → analyze → detect_gaps
                    ↑______ 有缺口，生成后续问题 ____↓
                    ↓______ 无缺口 / 达到最大深度 ______→ compile_report → END

采用 shared_state 闭包模式：所有 Executable 节点共享一个 dict，
通过构造函数传入。PregelGraph 的 ConditionalRouter 无法访问 state，
因此 router 也通过闭包捕获 shared_state。
"""
from __future__ import annotations
import re
import uuid
import asyncio
import logging
import json
import math
from typing import TypedDict, Callable, Awaitable

# 先导入 workflow 包，打破 openjiuwen 内部的循环导入
# (graph → vertex → workflow.__init__ → workflow → graph)
import openjiuwen.core.workflow
from openjiuwen.core.graph.graph import PregelGraph
from openjiuwen.core.graph.executable import Executable
from openjiuwen.core.graph.pregel.constants import START, END
from openjiuwen.core.session.internal.workflow import WorkflowSession
from openjiuwen.core.common.constants.constant import INPUTS_KEY, CONFIG_KEY

from models.schemas import ChainNode, NodeStatus, Source, ResearchEvent
from agents.decomposer import decompose_topic
from agents.searcher import search_web, _extract_search_keywords, SearchOptions
from agents.analyzer import analyze_results
from agents.gap_detector import detect_gaps
from agents.report_generator import generate_report, _normalize_report_title
from utils.token_estimator import estimate_tokens
from config import config

logger = logging.getLogger(__name__)

# ==================== 全局限速协调标志 ====================
# 当任何 LLM 调用检测到 429/burst_rate 时设为 True，
# 后续任务的交错启动间隔自动加大，避免雪崩
_global_rate_limited = False

# 自适应交错启动间隔（秒）
_BASE_STAGGER = 1.0        # 正常情况：1 秒（原 500ms 太短，百炼 burst_rate 敏感）
_RATE_LIMIT_STAGGER = 2.5   # 检测到过限速后：2.5 秒（给 API 更多恢复时间）


def mark_rate_limited():
    """标记检测到限速错误，让后续任务自动加大间隔"""
    global _global_rate_limited
    if not _global_rate_limited:
        _global_rate_limited = True
        logger.warning('[rate_limit] 检测到限速错误，后续任务交错间隔将自动加大')


def get_stagger_interval() -> float:
    """获取当前应使用的交错启动间隔"""
    return _RATE_LIMIT_STAGGER if _global_rate_limited else _BASE_STAGGER


def _safe_score(value) -> float:
    """将模型评分转换为有限浮点数，异常时使用中性分。"""
    try:
        score = float(value)
        return score if math.isfinite(score) else 0.5
    except (TypeError, ValueError, OverflowError):
        return 0.5


def _extract_questions(raw) -> list[dict]:
    """从可能的嵌套 JSON 字符串中提取问题列表。

    LLM（尤其是 qwen3.6-plus）有时会将整个 follow_up_questions 数组
    作为 JSON 字符串嵌套在单个 question 字段中。此函数递归检测并
    展开这类嵌套结构，返回标准化的 dict 列表（含 question/category/score）。
    """
    if isinstance(raw, list):
        result = []
        for item in raw:
            result.extend(_extract_questions(item))
        return result

    if isinstance(raw, dict):
        q = raw.get('question', '')
        # 检查 question 字段是否是 JSON 数组字符串（LLM 嵌套 bug 的特征）
        if isinstance(q, str) and q.strip().startswith('[{'):
            try:
                parsed = json.loads(q)
                if isinstance(parsed, list):
                    nested = []
                    for p in parsed:
                        if isinstance(p, dict):
                            inner_q = str(p.get('question', '')).strip()
                            # 递归处理：内层 question 可能也是嵌套 JSON
                            if inner_q.startswith('[{'):
                                sub_results = _extract_questions(p)
                                nested.extend(sub_results)
                            else:
                                nested.append({
                                    'question': inner_q,
                                    'category': str(p.get('category', raw.get('category', ''))),
                                    # 优先用内层 score，缺失时 fallback 到外层
                                    'score': _safe_score(p.get('score', raw.get('score', 0.5)))
                                })
                        elif isinstance(p, str):
                            nested.append({
                                'question': p,
                                'category': str(raw.get('category', '')),
                                'score': _safe_score(raw.get('score', 0.5))
                            })
                    if nested:
                        return nested
            except (json.JSONDecodeError, TypeError):
                logger.warning(f'[gap_detect] 嵌套 JSON 解析失败: {q[:80]}...')
        return [raw]

    if isinstance(raw, str):
        # 尝试直接解析 JSON 字符串
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, list):
                return _extract_questions(parsed)
            if isinstance(parsed, dict):
                return _extract_questions(parsed)
        except (json.JSONDecodeError, TypeError):
            pass
        return [{'question': raw, 'category': '', 'score': 0.5}]

    return [{'question': str(raw), 'category': '', 'score': 0.5}]


# ==================== 状态定义 ====================

class ResearchState(TypedDict):
    """研究工作流全局状态（仅作类型提示，PregelGraph 不依赖此定义）"""
    topic: str                          # 研究话题
    max_depth: int                      # 最大研究深度
    max_iterations: int                 # 最大迭代次数
    search_scope: str                   # 搜索范围：web / academic / news
    max_search_count: int               # 最大搜索次数上限
    max_gap_nodes: int                  # 每轮 gap_detect 最多生成的追问数
    nodes: list[ChainNode]              # 所有问题链节点（累加）
    pending_nodes: list[str]            # 待处理节点ID列表
    processed_count: int                # 已处理迭代轮数
    search_count: int                   # 搜索调用总次数
    llm_call_count: int                 # LLM 调用总次数
    estimated_tokens: int               # 预估 Token 消耗总量
    tavily_error_count: int             # Tavily Key 错误累计次数
    tavily_disabled: bool               # 是否已禁用 Tavily
    ddg_disabled: bool                  # 是否已禁用 DuckDuckGo
    fallback_gap_used: bool             # 兼容旧任务的全局保底标记
    gap_attempts: dict[str, int]        # 每个节点的缺口检测尝试次数
    fallback_nodes: list[str]           # 已生成保底追问的父节点ID
    report: dict | None                 # 生成的研究报告数据
    _emit: Callable[[ResearchEvent], Awaitable[None]]  # SSE 事件回调


# ==================== 事件发送 ====================

async def _emit(event: ResearchEvent, state: dict):
    """从 state 取回调并发送事件"""
    cb = state.get('_emit')
    if cb:
        try:
            await cb(event)
        except Exception as e:
            logger.error(f'[_emit] 发送 {event.event_type} 失败: {e}')
    else:
        logger.warning(f'[_emit] state 中没有 _emit 回调! event={event.event_type}')


async def _gather_with_cancellation(tasks: list[asyncio.Task]):
    """父任务取消时，确保所有已创建子任务都被取消并回收。"""
    try:
        return await asyncio.gather(*tasks, return_exceptions=True)
    except asyncio.CancelledError:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        raise


def _synthesize_fallback_questions(
    checked_nodes: list[ChainNode],
    gap_results: dict,
    max_depth: int,
    limit: int,
) -> list[tuple[float, ChainNode, dict]]:
    """本轮没有任何追问时，按缺口描述合成保底子问题，避免只跑一层。

    仅在完全零追问时使用，每个任务最多触发一次。
    """
    from utils.scorer import calc_follow_up_score

    candidates = [
        node for node in checked_nodes
        if node.depth < max_depth and not node.is_root and not node.is_end
    ]

    def _priority(node: ChainNode) -> int:
        """INCONCLUSIVE 与检测失败的节点最需要追问。"""
        if node.status == NodeStatus.INCONCLUSIVE:
            return 0
        if gap_results.get(node.id, {}).get('degraded'):
            return 1
        return 2

    candidates.sort(key=_priority)

    selected: list[tuple[float, ChainNode, dict]] = []
    for node in candidates[:limit]:
        gap_info = gap_results.get(node.id, {})
        gap_text = (node.gap_description or gap_info.get('gap_summary') or '').strip()
        if gap_text:
            question = f'{node.question} 请补充「{gap_text[:60]}」的可验证证据、数据与最新进展。'
        else:
            question = f'{node.question} 请补充可验证的证据、数据与最新进展，并给出反例。'

        source_quality = 0.0
        if node.sources:
            source_quality = sum(s.relevance_score for s in node.sources) / len(node.sources)
        score = calc_follow_up_score(
            0.5,
            node.depth,
            node.status == NodeStatus.COMPLETED,
            len(node.sources),
            source_quality,
        )
        selected.append((
            score,
            node,
            {'question': question, 'category': node.edge_label or '深入验证', 'score': 0.5},
        ))
    return selected


# ==================== Executable 节点 ====================

class DecomposeNode(Executable):
    """拆解话题为初始子问题链"""

    def __init__(self, shared_state: dict):
        self._state = shared_state

    async def on_invoke(self, inputs, session, **kwargs):
        state = self._state
        topic = state['topic']
        max_depth = state.get('max_depth', config['MAX_DEPTH'])
        logger.info(f'[decompose] 开始拆解话题: "{topic[:50]}"')

        await _emit(ResearchEvent(event_type='progress', data={
            'message': f'正在拆解研究话题：{topic}',
            'stage': 'decompose'
        }), state)

        try:
            sub_questions = await decompose_topic(topic)
            logger.info(f'[decompose] LLM 返回 {len(sub_questions)} 个子问题')
            for i, sq in enumerate(sub_questions):
                logger.info(f'[decompose]   [{i+1}] {sq.get("question", sq)[:60]}')
        except Exception as e:
            logger.error(f'[decompose] 拆解失败: {e}', exc_info=True)
            sub_questions = [{'question': f'{topic} 的详细情况是什么？'}]

        # 创建根节点（用户原始话题）
        root_id = str(uuid.uuid4())[:8]
        root_node = ChainNode(
            id=root_id,
            question=topic,
            parent_id=None,
            depth=-1,
            status=NodeStatus.COMPLETED,
            conclusion=f'研究话题：{topic}',
            is_root=True,
        )
        await _emit(ResearchEvent(event_type='node_update', data=root_node.model_dump(mode='json')), state)
        logger.info(f'[decompose] 创建根节点 {root_id}: {topic[:40]}')

        nodes: list[ChainNode] = [root_node]
        pending: list[str] = []

        # 展开可能的嵌套问题（LLM 有时将列表嵌套为 JSON 字符串）
        expanded_questions = []
        for sq in sub_questions:
            expanded_questions.extend(_extract_questions(sq))

        for sq in expanded_questions:
            node_id = str(uuid.uuid4())[:8]
            node = ChainNode(
                id=node_id,
                question=sq.get('question', ''),
                parent_id=root_id,
                depth=0,
                status=NodeStatus.PENDING,
                edge_label=sq.get('category', ''),
            )
            nodes.append(node)
            pending.append(node_id)

            await _emit(ResearchEvent(event_type='node_update', data=node.model_dump(mode='json')), state)
            logger.info(f'[decompose] 创建子节点 {node_id}: {node.question[:40]}')

        # 统计 LLM 调用和 Token（decompose 调用 1 次）
        llm_calls = 1
        tokens = estimate_tokens(topic)
        for sq in sub_questions:
            tokens += estimate_tokens(sq.get('question', ''))
            tokens += estimate_tokens(sq.get('category', ''))

        # 写入 shared_state（替代 LangGraph 的 return + reducer）
        state['nodes'].extend(nodes)
        state['pending_nodes'] = pending
        state['processed_count'] = 0
        state['llm_call_count'] = state.get('llm_call_count', 0) + llm_calls
        state['estimated_tokens'] = state.get('estimated_tokens', 0) + tokens

        logger.info(f'[decompose] 返回: 1 个根节点 + {len(pending)} 个子节点, +{llm_calls} LLM, +{tokens} tokens')
        return {}


class SearchNode(Executable):
    """处理当前层所有待搜索节点：并行执行搜索，受 max_search_count 预算控制"""

    def __init__(self, shared_state: dict):
        self._state = shared_state

    async def on_invoke(self, inputs, session, **kwargs):
        state = self._state
        pending = list(state['pending_nodes'])
        logger.info(f'[search] 开始搜索, 待处理节点数: {len(pending)}（并行）')

        if not pending:
            logger.info('[search] 无待处理节点，跳过')
            state['pending_nodes'] = []
            return {}

        all_nodes = {n.id: n for n in state['nodes']}

        # ---- 搜索预算控制 ----
        current_search = state.get('search_count', 0)
        max_search = state.get('max_search_count', config['MAX_SEARCH_COUNT'])
        remaining = max_search - current_search

        if remaining <= 0:
            logger.info(f'[search] 搜索预算已用完 ({current_search}/{max_search})，所有 pending 节点标记为 ENDED')
            for nid in pending:
                node = all_nodes.get(nid)
                if node:
                    node.status = NodeStatus.ENDED
                    node.conclusion = '因搜索次数限制，该问题未被研究'
            await _emit(ResearchEvent(event_type='progress', data={
                'message': f'搜索预算已用完 ({current_search}/{max_search})，正在生成报告...',
                'stage': 'complete'
            }), state)
            state['pending_nodes'] = []
            return {}

        if len(pending) > remaining:
            logger.warning(
                f'[search] 待处理 {len(pending)} 个节点，超出预算 {remaining}，'
                f'仅处理前 {remaining} 个，其余 {len(pending) - remaining} 个标记为 ENDED'
            )
            executed_ids = pending[:remaining]
            skipped_ids = pending[remaining:]
            for nid in skipped_ids:
                node = all_nodes.get(nid)
                if node:
                    node.status = NodeStatus.ENDED
                    node.conclusion = '因搜索次数限制，该问题未被研究'
                    await _emit(ResearchEvent(event_type='node_update', data=node.model_dump(mode='json')), state)
        else:
            executed_ids = pending
            skipped_ids = []

        # 批量发送进度事件
        node_names = [all_nodes[nid].question[:30] for nid in executed_ids if nid in all_nodes]
        await _emit(ResearchEvent(event_type='progress', data={
            'message': f'正在并行搜索 {len(executed_ids)} 个问题：{"; ".join(node_names)}',
            'stage': 'search'
        }), state)

        # 限制并发的信号量
        semaphore = asyncio.Semaphore(config['MAX_CONCURRENT_SEARCHES'])

        # Tavily / DDG 错误计数与禁用状态（单次任务内累计）
        tavily_error_count = state.get('tavily_error_count', 0)
        tavily_disabled = state.get('tavily_disabled', False)
        ddg_disabled = state.get('ddg_disabled', False)

        async def _search_single(node_id: str) -> ChainNode | None:
            nonlocal tavily_error_count, tavily_disabled, ddg_disabled
            async with semaphore:
                node = all_nodes.get(node_id)
                if not node:
                    logger.warning(f'[search] 节点 {node_id} 不存在，跳过')
                    return None

                logger.info(f'[search] 搜索: {node.question[:50]}')

                node.status = NodeStatus.SEARCHING

                def on_tavily_key_error():
                    nonlocal tavily_error_count, tavily_disabled
                    tavily_error_count += 1
                    logger.warning(f'[search] Tavily Key 错误 #{tavily_error_count}')
                    if tavily_error_count >= 5 and not tavily_disabled:
                        tavily_disabled = True
                        asyncio.create_task(_emit(ResearchEvent(
                            event_type='tavily_key_error',
                            data={'message': 'Tavily API Key 已连续出错 5 次，请检查配置。当前将使用其他搜索引擎继续完成研究。'},
                        ), state))

                ddg_error_count = 0

                def on_ddg_error():
                    nonlocal ddg_error_count, ddg_disabled
                    ddg_error_count += 1
                    logger.warning(f'[search] DuckDuckGo 错误 #{ddg_error_count}')
                    if ddg_error_count >= 3 and not ddg_disabled:
                        ddg_disabled = True
                        logger.warning('[search] DuckDuckGo 已连续失败 3 次，已自动禁用')

                try:
                    # 用 LLM 提取搜索关键词，替代原始长问题，避免搜索引擎分词错误
                    search_query = await _extract_search_keywords(node.question)
                    search_results = await search_web(
                        search_query,
                        options=SearchOptions(
                            tavily_disabled=tavily_disabled,
                            on_tavily_key_error=on_tavily_key_error,
                            ddg_disabled=ddg_disabled,
                            on_ddg_error=on_ddg_error,
                            search_scope=state.get('search_scope', 'web'),
                        ),
                    )
                    logger.info(f'[search] 搜索完成 [{node.id}], 结果数: {len(search_results)}')
                except Exception as e:
                    logger.error(f'[search] 搜索异常 [{node.id}]: {e}')
                    search_results = []

                # 并行获取各结果页面的完整正文，补充 snippet；记录内容完整度供分析判定
                async def _fetch_full(r: dict) -> tuple[str, str]:
                    from agents.searcher import fetch_page_content
                    full = await fetch_page_content(r['url'])
                    if full:
                        return full, 'full'
                    return r['snippet'], 'snippet'

                full_contents = await asyncio.gather(
                    *[_fetch_full(r) for r in search_results],
                    return_exceptions=True,
                )

                node.sources = [
                    Source(
                        title=r['title'],
                        url=r['url'],
                        snippet=content[0] if not isinstance(content, Exception) else r['snippet'],
                        relevance_score=r.get('score', 0.5),
                        content_type=content[1] if not isinstance(content, Exception) else 'snippet',
                    )
                    for r, content in zip(search_results, full_contents)
                ]
                node.status = NodeStatus.ANALYZING
                return node

        # 并行执行所有搜索（错误隔离）
        results = await asyncio.gather(
            *[_search_single(nid) for nid in executed_ids],
            return_exceptions=True,
        )

        updated_nodes: list[ChainNode] = []
        for i, r in enumerate(results):
            nid = executed_ids[i]
            if isinstance(r, Exception):
                logger.error(f'[search] 协程异常 [{nid}]: {r}')
                node = all_nodes.get(nid)
                if node:
                    node.status = NodeStatus.ANALYZING
                    node.sources = []
                    updated_nodes.append(node)
                    logger.warning(f'[search] 异常节点 {nid} 降级为 ANALYZING')
                continue
            if r is not None:
                updated_nodes.append(r)

        # 批量发送更新事件
        for node in updated_nodes:
            await _emit(ResearchEvent(event_type='node_update', data=node.model_dump(mode='json')), state)

        # 累加搜索次数（每个已执行节点一次搜索）
        search_increment = len(executed_ids)

        # 统计平均来源数
        total_sources = sum(len(n.sources) for n in updated_nodes)
        avg_sources = total_sources / len(updated_nodes) if updated_nodes else 0

        logger.info(
            f'[search] 完成, 更新了 {len(updated_nodes)} 个节点, +{search_increment} 次搜索, '
            f'累计={current_search + search_increment}/{max_search}, avg_sources={avg_sources:.1f}'
        )

        # 写入 shared_state
        state['nodes'].extend(updated_nodes)
        state['pending_nodes'] = []
        state['search_count'] = state.get('search_count', 0) + search_increment
        state['llm_call_count'] = state.get('llm_call_count', 0) + search_increment
        state['tavily_error_count'] = tavily_error_count
        state['tavily_disabled'] = tavily_disabled
        state['ddg_disabled'] = ddg_disabled
        return {}


class AnalyzeNode(Executable):
    """分析搜索结果为结论（并行）"""

    def __init__(self, shared_state: dict):
        self._state = shared_state

    async def on_invoke(self, inputs, session, **kwargs):
        state = self._state
        all_nodes = {n.id: n for n in state['nodes']}
        analyzing_nodes = [
            n for n in all_nodes.values()
            if n.status == NodeStatus.ANALYZING
        ]
        logger.info(f'[analyze] 开始分析, 待分析节点数: {len(analyzing_nodes)}（并行）')

        if not analyzing_nodes:
            logger.info('[analyze] 无待分析节点')
            return {}

        # 批量进度事件
        node_names = [n.question[:30] for n in analyzing_nodes]
        await _emit(ResearchEvent(event_type='progress', data={
            'message': f'正在并行分析 {len(analyzing_nodes)} 个问题：{"; ".join(node_names)}',
            'stage': 'analyze'
        }), state)

        semaphore = asyncio.Semaphore(config['MAX_CONCURRENT_ANALYSES'])

        # 分析失败时的友好占位文本（避免把原始 LLM 错误堆栈暴露给用户）
        analysis_failed_conclusion = '该问题当前无法完成分析，已自动标记为待完善。'
        analysis_failed_gap = '分析服务暂时不可用或输入内容触发安全策略，请稍后重试或调整问题表述。'

        async def _analyze_single(node: ChainNode) -> ChainNode:
            async with semaphore:
                logger.info(f'[analyze] 分析: {node.question[:50]}')

                search_dicts = [
                    {
                        'title': s.title, 'url': s.url, 'snippet': s.snippet,
                        'content_type': getattr(s, 'content_type', 'snippet'),
                    }
                    for s in node.sources
                ]

                try:
                    analysis = await analyze_results(node.question, search_dicts)
                    node.conclusion = analysis['conclusion']
                    node.knowledge_gap = not analysis['is_conclusive']
                    node.gap_description = analysis.get('gap_description', '')
                    node.status = NodeStatus.COMPLETED if analysis['is_conclusive'] else NodeStatus.INCONCLUSIVE
                    logger.info(f'[analyze] 结论 [{node.id}]: {node.status}, gap={node.knowledge_gap}')
                except Exception as e:
                    # 原始异常已在 analyzer.py 中经过重试，仍失败时记录日志但不对用户暴露
                    logger.error(f'[analyze] 分析失败 [{node.id}]: {e}', exc_info=True)
                    node.conclusion = analysis_failed_conclusion
                    node.knowledge_gap = True
                    node.gap_description = analysis_failed_gap
                    node.status = NodeStatus.INCONCLUSIVE

                return node

        # 延迟在子协程内执行，父协程取消时可统一回收全部任务
        stagger = get_stagger_interval()

        async def _analyze_with_delay(index: int, node: ChainNode):
            if index > 0:
                await asyncio.sleep(stagger)
            return await _analyze_single(node)

        tasks = [
            asyncio.create_task(_analyze_with_delay(i, node))
            for i, node in enumerate(analyzing_nodes)
        ]
        results = await _gather_with_cancellation(tasks)

        updated_nodes: list[ChainNode] = []
        failed_count = 0
        for i, r in enumerate(results):
            if isinstance(r, Exception):
                logger.error(f'[analyze] 协程异常: {r}', exc_info=True)
                # 异常节点降级为 INCONCLUSIVE，确保不丢失
                node = analyzing_nodes[i]
                node.status = NodeStatus.INCONCLUSIVE
                node.conclusion = analysis_failed_conclusion
                node.gap_description = analysis_failed_gap
                node.knowledge_gap = True
                updated_nodes.append(node)
                failed_count += 1
                logger.warning(f'[analyze] 异常节点 {node.id} 降级为 INCONCLUSIVE')
                continue
            if r.status == NodeStatus.INCONCLUSIVE and r.conclusion == analysis_failed_conclusion:
                failed_count += 1
            updated_nodes.append(r)

        # 批量发送更新事件
        for node in updated_nodes:
            await _emit(ResearchEvent(event_type='node_update', data=node.model_dump(mode='json')), state)

        # 统计 LLM 调用和 Token（每个成功分析的节点一次 LLM 调用）
        llm_calls = len([r for r in results if not isinstance(r, Exception)])
        tokens = 0
        for i, r in enumerate(results):
            if not isinstance(r, Exception):
                node = analyzing_nodes[i]
                tokens += estimate_tokens(node.question)
                for s in node.sources:
                    tokens += estimate_tokens(s.title)
                    tokens += estimate_tokens(s.snippet)
                tokens += estimate_tokens(node.conclusion)

        logger.info(
            f'[analyze] 完成, 分析了 {len(updated_nodes)} 个节点, '
            f'+{llm_calls} LLM, failed={failed_count}, +{tokens} tokens'
        )

        # 写入 shared_state
        state['nodes'].extend(updated_nodes)
        state['llm_call_count'] = state.get('llm_call_count', 0) + llm_calls
        state['estimated_tokens'] = state.get('estimated_tokens', 0) + tokens
        return {}


class GapDetectNode(Executable):
    """检测知识缺口，生成后续研究问题（并行，带评分剪枝）"""

    def __init__(self, shared_state: dict):
        self._state = shared_state

    async def on_invoke(self, inputs, session, **kwargs):
        state = self._state
        all_nodes = {n.id: n for n in state['nodes']}

        completed_nodes = [
            n for n in all_nodes.values()
            if n.status in (NodeStatus.COMPLETED, NodeStatus.INCONCLUSIVE)
        ]
        max_depth = state.get('max_depth', config['MAX_DEPTH'])
        max_gap_nodes = state.get('max_gap_nodes', config['MAX_GAP_NODES'])

        # INCONCLUSIVE 节点占比控制：高占比时启用「限制模式」而非「排除模式」
        inconclusive_threshold = 0.73
        inconclusive_limit_mode = False

        completed_count = sum(1 for n in completed_nodes if n.status == NodeStatus.COMPLETED)
        inconclusive_count = sum(1 for n in completed_nodes if n.status == NodeStatus.INCONCLUSIVE)
        inconclusive_ratio = 0.0

        if completed_nodes:
            inconclusive_ratio = inconclusive_count / len(completed_nodes)
            if inconclusive_ratio > inconclusive_threshold:
                inconclusive_limit_mode = True
                logger.warning(
                    f'[gap_detect] INCONCLUSIVE 占比 {inconclusive_ratio:.0%} 过高（>{inconclusive_threshold:.0%}），'
                    '本轮对 INCONCLUSIVE 节点限制为每节点最多 1 个追问（不排除、不终止）'
                )

        _ratio_display = f'{inconclusive_ratio:.0%}' if completed_nodes else 'N/A'
        logger.info(
            f'[gap_detect] 节点状态分布: COMPLETED={completed_count}, '
            f'INCONCLUSIVE={inconclusive_count}, ratio={_ratio_display}, '
            f'限制模式={inconclusive_limit_mode}'
        )

        # 筛选需要检测的节点：失败节点允许重试，但每个节点最多尝试两次
        gap_attempts = state.setdefault('gap_attempts', {})
        completed_nodes = [
            n for n in all_nodes.values()
            if n.status in (NodeStatus.COMPLETED, NodeStatus.INCONCLUSIVE)
        ]
        nodes_to_check = []
        skipped_by_limit = []
        for node in completed_nodes:
            if node.depth >= max_depth:
                continue
            if node.is_root or node.gap_detected:
                continue
            if gap_attempts.get(node.id, 0) < 2:
                nodes_to_check.append(node)
            else:
                skipped_by_limit.append(node)
        already_detected = sum(1 for n in completed_nodes if n.gap_detected)

        logger.info(
            f'[gap_detect] 开始检测缺口, 完成节点数: {len(completed_nodes)}, '
            f'已检测: {already_detected}, 待检测: {len(nodes_to_check)}, '
            f'达到重试上限: {len(skipped_by_limit)}, '
            f'max_depth={max_depth}, max_gap_nodes={max_gap_nodes}（并行）'
        )

        if not nodes_to_check and not skipped_by_limit:
            logger.info('[gap_detect] 所有节点达到最大深度或已检测完毕，跳过检测')
            await _emit(ResearchEvent(event_type='progress', data={
                'message': '所有问题链研究完成，正在生成报告...',
                'stage': 'complete'
            }), state)
            state['pending_nodes'] = []
            return {}

        # 没有可调用模型的节点时，也继续走保底逻辑，避免失败分支被静默丢弃
        if not nodes_to_check:
            logger.info('[gap_detect] 本轮仅剩达到重试上限的失败节点，进入保底追问')

        semaphore = asyncio.Semaphore(config['MAX_CONCURRENT_ANALYSES'])

        async def _gap_detect_single(node: ChainNode) -> tuple[ChainNode, dict]:
            async with semaphore:
                attempt = gap_attempts.get(node.id, 0) + 1
                gap_attempts[node.id] = attempt
                try:
                    gaps = await detect_gaps(
                        question=node.question,
                        conclusion=node.conclusion,
                        is_conclusive=node.status == NodeStatus.COMPLETED,
                        depth=node.depth,
                        max_depth=max_depth,
                    )
                    degraded = bool(gaps.get('degraded')) or (
                        gaps.get('has_gaps') and not gaps.get('follow_up_questions')
                    )
                    if degraded:
                        gaps = {**gaps, 'degraded': True}
                    logger.info(
                        '[gap_detect] 节点 %s: attempt=%s, has_gaps=%s, follow_ups=%s个, degraded=%s',
                        node.id, attempt, gaps.get('has_gaps'),
                        len(gaps.get('follow_up_questions', [])), degraded,
                    )
                    return node, gaps
                except Exception as e:
                    logger.error(
                        '[gap_detect] 缺口检测失败 [attempt=%s, 节点=%s]: %s',
                        attempt, node.id, e,
                    )
                    return node, {
                        'has_gaps': False,
                        'gap_summary': '',
                        'follow_up_questions': [],
                        'degraded': True,
                    }

        # 延迟在子协程内执行，避免父协程在交错等待取消时遗留任务
        gap_stagger = get_stagger_interval()

        async def _gap_detect_with_delay(index: int, node: ChainNode):
            if index > 0:
                await asyncio.sleep(gap_stagger)
            return await _gap_detect_single(node)

        gap_tasks = [
            asyncio.create_task(_gap_detect_with_delay(i, node))
            for i, node in enumerate(nodes_to_check)
        ]
        results = await _gather_with_cancellation(gap_tasks)

        # 收集所有追问及其综合评分
        from utils.scorer import calc_follow_up_score

        # 预处理：收集所有 follow_ups 的原始 LLM 分数，用于跨节点 Min-Max 归一化
        all_llm_scores: list[float] = []
        for r in results:
            if isinstance(r, Exception):
                continue
            _node, _gaps = r
            if _gaps.get('has_gaps') and _gaps.get('follow_up_questions'):
                for _fq in _gaps['follow_up_questions']:
                    for _eq in _extract_questions(_fq):
                        raw = _eq.get('score', 0.5)
                        if not isinstance(raw, (int, float)) or raw < 0 or raw > 1:
                            raw = 0.5
                        all_llm_scores.append(raw)

        # Min-Max 归一化参数（仅当分数有差异时启用）
        _norm_min = min(all_llm_scores) if all_llm_scores else 0.0
        _norm_range = (max(all_llm_scores) - _norm_min) if all_llm_scores else 0.0

        # 收集所有追问：每个父节点先局部取 top3，再进入全局池
        scored_questions: list[tuple[float, ChainNode, dict]] = []
        for r in results:
            if isinstance(r, Exception):
                logger.error(f'[gap_detect] 协程异常: {r}')
                continue

            node, gaps = r

            # 只有正常判定无缺口或拿到有效追问才标记已检测；
            # 失败节点保留重试资格，避免下一轮被永久跳过。
            valid_follow_ups = bool(gaps.get('follow_up_questions'))
            is_degraded = bool(gaps.get('degraded'))
            should_mark_detected = not is_degraded and (
                gaps.get('has_gaps') is False
                or valid_follow_ups
                or gaps.get('has_gaps') is True
            )
            node.gap_detected = should_mark_detected
            logger.debug(
                '[gap_detect] 节点 %s 状态: attempt=%s, gap_detected=%s, degraded=%s',
                node.id, gap_attempts.get(node.id, 0),
                node.gap_detected, is_degraded,
            )
            await _emit(
                ResearchEvent(
                    event_type='node_update',
                    data=node.model_dump(mode='json'),
                ),
                state,
            )

            if gaps.get('has_gaps') and gaps.get('follow_up_questions'):
                # 展开可能的嵌套问题（LLM 有时将列表嵌套为 JSON 字符串）
                expanded_questions = []
                for fq in gaps['follow_up_questions']:
                    expanded_questions.extend(_extract_questions(fq))

                # 计算父节点来源质量均分
                source_quality = 0.0
                if node.sources:
                    source_quality = sum(s.relevance_score for s in node.sources) / len(node.sources)

                # 对该父节点的追问单独评分并取 top3
                parent_scored: list[tuple[float, ChainNode, dict]] = []
                for fq in expanded_questions:
                    llm_score = fq.get('score', 0.5)
                    # 确保 LLM 评分在合法范围
                    if not isinstance(llm_score, (int, float)) or llm_score < 0 or llm_score > 1:
                        llm_score = 0.5
                    # 跨节点归一化：消除不同 LLM 调用的系统性偏差
                    if _norm_range > 0:
                        llm_score = (llm_score - _norm_min) / _norm_range
                    final_score = calc_follow_up_score(
                        llm_score,
                        node.depth,
                        node.status == NodeStatus.COMPLETED,
                        len(node.sources),
                        source_quality,
                    )
                    parent_scored.append((final_score, node, fq))
                    logger.debug(
                        '[gap_detect] 评分 %.2f (LLM=%.2f) -> %s',
                        final_score, llm_score, fq.get('question', '')[:40],
                    )

                parent_scored.sort(key=lambda x: x[0], reverse=True)
                # 限制模式下，INCONCLUSIVE 父节点最多保留 1 个追问
                if inconclusive_limit_mode and node.status == NodeStatus.INCONCLUSIVE:
                    kept = parent_scored[:1]
                else:
                    kept = parent_scored[:3]
                dropped = parent_scored[len(kept):]
                if dropped:
                    logger.info(f'[gap_detect] 父节点 {node.id} 追问截断: {len(parent_scored)} 个 → 保留 {len(kept)} 个')
                scored_questions.extend(kept)

        # 全局剪枝：先保底、再竞争，确保每个有 gap 的父节点至少保留 1 个 follow_up
        from collections import defaultdict

        total_before = len(scored_questions)

        # 按父节点分组
        by_parent: dict[str, list[tuple[float, ChainNode, dict]]] = defaultdict(list)
        for sq in scored_questions:
            by_parent[sq[1].id].append(sq)

        # 阶段1：每个父节点保底取最高分 1 个
        selected: list[tuple[float, ChainNode, dict]] = []
        guaranteed_ids: set[int] = set()
        for parent_id, items in by_parent.items():
            items.sort(key=lambda x: x[0], reverse=True)
            selected.append(items[0])
            guaranteed_ids.add(id(items[0]))

        # 阶段2：剩余名额按全局分数竞争填充
        remaining = [sq for sq in scored_questions if id(sq) not in guaranteed_ids]
        remaining.sort(key=lambda x: x[0], reverse=True)
        slots = max_gap_nodes - len(selected)
        if slots > 0:
            selected.extend(remaining[:slots])
        elif slots < 0:
            # 保底数量超过 max_gap_nodes，按分数截断
            selected.sort(key=lambda x: x[0], reverse=True)
            selected = selected[:max_gap_nodes]

        # 最终按分数排序，保持日志一致性
        selected.sort(key=lambda x: x[0], reverse=True)
        selected_set = set(id(sq) for sq in selected)
        skipped = [sq for sq in scored_questions if id(sq) not in selected_set]

        if skipped:
            logger.info(f'[gap_detect] 剪枝: {total_before} 个追问 → 保留 {len(selected)} 个，丢弃 {len(skipped)} 个')
            for s in skipped[:3]:
                logger.debug(
                    '[gap_detect]   丢弃: [score=%.2f] %s',
                    s[0], s[2].get('question', '')[:50],
                )

        # 最终安全校验：过滤 question 仍含原始 JSON 的异常条目
        valid_selected = [
            sq for sq in selected
            if not sq[2].get('question', '').strip().startswith('[{')
        ]
        if len(valid_selected) < len(selected):
            dropped = len(selected) - len(valid_selected)
            logger.warning(f'[gap_detect] 安全过滤: 丢弃 {dropped} 个异常追问（question 含原始 JSON）')
        selected = valid_selected

        # 按失败节点分别保底：部分分支成功时，其他失败分支也不能被静默跳过
        gap_map = {
            r[0].id: r[1]
            for r in results
            if not isinstance(r, Exception)
        }
        existing_parent_ids = {
            n.parent_id for n in all_nodes.values() if n.parent_id
        }
        fallback_parent_ids = set(state.get('fallback_nodes', []))
        fallback_candidates = []
        for node in nodes_to_check + skipped_by_limit:
            gaps = gap_map.get(node.id, {})
            has_valid_child = any(sq[1].id == node.id for sq in selected)
            has_valid_result = bool(gaps.get('follow_up_questions'))
            # 仅对降级且无有效追问、且尚未作为父节点的失败节点做保底
            if not gaps.get('degraded'):
                continue
            if has_valid_result or has_valid_child:
                continue
            if node.id in existing_parent_ids or node.id in fallback_parent_ids:
                continue
            fallback_candidates.append(node)

        if fallback_candidates:
            fallback_limit = max(0, max_gap_nodes - len(selected))
            fallback_selected = _synthesize_fallback_questions(
                fallback_candidates, gap_map, max_depth, fallback_limit,
            )
            if fallback_selected:
                selected.extend(fallback_selected)
                state['fallback_gap_used'] = True
                fallback_parent_ids.update(sq[1].id for sq in fallback_selected)
                state['fallback_nodes'] = list(fallback_parent_ids)
                logger.warning(
                    '[gap_detect] 失败节点保底追问 %s 个，来源节点=%s',
                    len(fallback_selected), [sq[1].id for sq in fallback_selected],
                )

        new_nodes: list[ChainNode] = []
        new_pending: list[str] = []

        for score, parent, fq in selected:
            child_id = str(uuid.uuid4())[:8]
            child_node = ChainNode(
                id=child_id,
                question=fq.get('question', ''),
                parent_id=parent.id,
                depth=parent.depth + 1,
                status=NodeStatus.PENDING,
                edge_label=fq.get('category', ''),
            )
            new_nodes.append(child_node)
            new_pending.append(child_id)
            logger.info(
                '[gap_detect] 生成子问题 %s (score=%.2f, depth=%s): %s',
                child_id, score, child_node.depth, child_node.question[:50],
            )

        # 批量发送新节点事件
        for child_node in new_nodes:
            await _emit(ResearchEvent(event_type='node_update', data=child_node.model_dump(mode='json')), state)

        if not new_pending:
            logger.info('[gap_detect] 无新待处理节点，流程即将结束')
            await _emit(ResearchEvent(event_type='progress', data={
                'message': '所有问题链研究完成，正在生成报告...',
                'stage': 'complete'
            }), state)

        # 统计 LLM 调用和 Token
        llm_calls = len([r for r in results if not isinstance(r, Exception)])
        tokens = 0
        for r in results:
            if not isinstance(r, Exception):
                node, gaps = r
                tokens += estimate_tokens(node.question)
                tokens += estimate_tokens(node.conclusion)
                for fq in gaps.get('follow_up_questions', []):
                    tokens += estimate_tokens(fq.get('question', ''))
                    tokens += estimate_tokens(fq.get('category', ''))

        iteration = state.get('processed_count', 0) + 1
        logger.info(
            '[gap_detect] 返回: %s 新节点, %s 新待处理, 迭代轮次=%s, +%s LLM, +%s tokens',
            len(new_nodes), len(new_pending), iteration, llm_calls, tokens,
        )

        # 写入 shared_state
        state['nodes'].extend(new_nodes)
        state['pending_nodes'] = new_pending
        state['processed_count'] = iteration
        state['llm_call_count'] = state.get('llm_call_count', 0) + llm_calls
        state['estimated_tokens'] = state.get('estimated_tokens', 0) + tokens
        return {}


class CompileReportNode(Executable):
    """编译最终研究报告，并生成结束节点"""

    def __init__(self, shared_state: dict):
        self._state = shared_state

    async def on_invoke(self, inputs, session, **kwargs):
        state = self._state
        all_nodes = {n.id: n for n in state['nodes']}
        logger.info(f'[report] 编译报告, 总节点数: {len(all_nodes)}')

        # 将残留的中间状态节点标记为 ENDED（因 MAX_ITERATIONS 截断未被处理）
        unfinished_statuses = (NodeStatus.PENDING, NodeStatus.SEARCHING, NodeStatus.ANALYZING)
        unfinished_nodes = [n for n in all_nodes.values() if n.status in unfinished_statuses]
        if unfinished_nodes:
            logger.info(f'[report] 发现 {len(unfinished_nodes)} 个未完成节点，标记为 ENDED')
            for node in unfinished_nodes:
                node.status = NodeStatus.ENDED
                node.conclusion = '因迭代次数限制，该问题未被深入研究'
                await _emit(ResearchEvent(event_type='node_update', data=node.model_dump(mode='json')), state)

        await _emit(ResearchEvent(event_type='progress', data={
            'message': '正在生成研究报告...',
            'stage': 'report'
        }), state)

        # 生成完整的结构化报告
        all_node_dicts = [n.model_dump(mode='json') for n in all_nodes.values()]
        generated = await generate_report(state['topic'], all_node_dicts)
        logger.info(f'[report] 报告生成完成，摘要长度: {len(generated.get("summary", ""))}')

        # 统计 LLM 调用和 Token（报告生成调用 1 次）
        llm_calls = 1
        tokens = estimate_tokens(state['topic'])
        for n in all_nodes.values():
            tokens += estimate_tokens(n.question)
            tokens += estimate_tokens(n.conclusion)
        tokens += estimate_tokens(generated.get('summary', ''))
        tokens += estimate_tokens(generated.get('full_markdown', ''))

        # 彻底修复：不再信任 generated.title（LLM 可能用参考文献标题填充此字段）
        from agents.report_generator import (
            _generate_report_title, _looks_like_source_title, _normalize_report_title,
        )

        raw_topic = state['topic']
        full_md = generated.get('full_markdown', '')

        # 步骤1：从 full_markdown 提取 H1（兼容 ATX / Setext / 纯文本首行）
        md_h1 = ''
        if full_md:
            atx_m = re.match(r'^#\s+(.+)$', full_md, re.MULTILINE)
            if atx_m:
                md_h1 = atx_m.group(1).strip()
            else:
                setext_m = re.match(r'^(.+?)\n[=-]+\n', full_md, re.MULTILINE)
                if setext_m:
                    md_h1 = setext_m.group(1).strip()

            if not md_h1 and full_md:
                first_line = full_md.split('\n')[0].strip()
                if first_line and not first_line.startswith('#') and not first_line.startswith('```'):
                    md_h1 = first_line

        # 步骤2：判断并决定最终标题
        gen_title = generated.get('title', '')

        logger.info(
            f'[TITLE-TRACE] full_md_H1="{md_h1[:50] if md_h1 else "(空)"}", '
            f'generated.title="{gen_title[:50] if gen_title else "(空)"}"'
        )

        if md_h1 and not _looks_like_source_title(md_h1):
            report_title = md_h1
            logger.info(f'[TITLE-TRACE] ★ 使用full_markdown中的专业标题: "{report_title}"')
        elif md_h1 and _looks_like_source_title(md_h1):
            report_title = _generate_report_title(raw_topic)
            logger.warning(f'[TITLE-TRACE] full_markdown H1是来源标题→替换: "{md_h1[:40]}" → "{report_title}"')
            full_md = _normalize_report_title(full_md, report_title)
        else:
            # 无 H1 时优先复用报告生成结果中的语义标题
            if gen_title and not _looks_like_source_title(gen_title):
                report_title = gen_title
            else:
                report_title = _generate_report_title(raw_topic)
            logger.info(f'[TITLE-TRACE] full_markdown无H1 → 使用生成/兜底标题: "{report_title}"')

        # 标题与正文保持唯一且一致；无 H1 时注入，来源标题统一替换
        if md_h1 != report_title:
            full_md = _normalize_report_title(full_md, report_title)

        report = {
            'topic': state['topic'],
            'title': report_title,
            'total_nodes': len(all_nodes),
            'conclusive_count': sum(
                1 for n in all_nodes.values()
                if n.status == NodeStatus.COMPLETED and not n.is_root and not n.is_end
            ),
            'inconclusive_count': sum(
                1 for n in all_nodes.values()
                if n.status == NodeStatus.INCONCLUSIVE and not n.is_root and not n.is_end
            ),
            'ended_count': len(unfinished_nodes),
            'search_count': state.get('search_count', 0),
            'llm_call_count': state.get('llm_call_count', 0) + llm_calls,
            'estimated_tokens': state.get('estimated_tokens', 0) + tokens,
            'content': full_md,
            'summary': generated.get('summary', ''),
            'key_findings': generated.get('key_findings', []),
            'gaps': generated.get('gaps', ''),
            'recommendations': generated.get('recommendations', ''),
            'references': generated.get('references', [])
        }
        logger.info(
            f'[report] 统计: total={report["total_nodes"]}, ok={report["conclusive_count"]}, '
            f'gap={report["inconclusive_count"]}, ended={report["ended_count"]}, '
            f'search={report["search_count"]}, llm={report["llm_call_count"]}, tokens={report["estimated_tokens"]}'
        )

        await _emit(ResearchEvent(event_type='report', data=report), state)

        # 生成结束节点（独立节点，不连线到任何父节点）
        summary_text = generated.get('summary', '')
        end_conclusion = summary_text if summary_text else (
            f'研究完成：共 {report["total_nodes"]} 个节点，'
            f'{report["conclusive_count"]} 个结论明确，'
            f'{report["inconclusive_count"]} 个待完善'
        )
        end_node = ChainNode(
            id=f'end-{str(uuid.uuid4())[:8]}',
            question='最终回答',
            parent_id=None,
            depth=0,
            status=NodeStatus.ENDED,
            is_end=True,
            conclusion=end_conclusion,
        )
        await _emit(ResearchEvent(event_type='node_update', data=end_node.model_dump(mode='json')), state)

        # 写回完整指标，确保数据库与 Agent 返回包含报告生成调用
        state['llm_call_count'] = report['llm_call_count']
        state['estimated_tokens'] = report['estimated_tokens']
        state['processed_count'] = state.get('processed_count', 0) + 1
        state['nodes'].extend([end_node])
        state['report'] = report
        return {}


# ==================== 路由函数 ====================

def make_router(shared_state: dict):
    """创建条件路由 selector（闭包捕获 shared_state）

    PregelGraph 的 ConditionalRouter 调用 selector 时传入 state=None，
    因此必须通过闭包捕获 shared_state 来读取路由决策所需的数据。
    """
    def router() -> str:
        pending = shared_state.get('pending_nodes', [])
        processed = shared_state.get('processed_count', 0)
        search_count = shared_state.get('search_count', 0)
        max_iterations = shared_state.get('max_iterations', config['MAX_ITERATIONS'])
        max_search = shared_state.get('max_search_count', config['MAX_SEARCH_COUNT'])

        # 搜索次数超限 → 直接结束
        if search_count >= max_search:
            logger.info(f'[router] 搜索次数 {search_count} >= {max_search}，停止探索')
            return 'compile_report'

        # 迭代轮数超限 → 结束
        if processed >= max_iterations:
            logger.info(f'[router] 迭代轮数 {processed} >= {max_iterations}，停止探索')
            return 'compile_report'

        if not pending:
            logger.info(
                '[router] pending=0, processed=%s, search=%s/%s，无待处理节点，进入报告生成',
                processed, search_count, max_search,
            )
            return 'compile_report'

        decision = 'search'
        logger.info(
            '[router] pending=%s, processed=%s, search=%s, max_search=%s, 决策=%s',
            len(pending), processed, search_count, max_search, decision,
        )
        return decision

    return router


# ==================== 构建工作流图 ====================

def build_research_graph(shared_state: dict) -> PregelGraph:
    """构建 openjiuwen PregelGraph 研究工作流"""
    graph = PregelGraph()

    # 添加节点（传入 shared_state）
    graph.add_node('decompose', DecomposeNode(shared_state))
    graph.add_node('search', SearchNode(shared_state))
    graph.add_node('analyze', AnalyzeNode(shared_state))
    graph.add_node('gap_detect', GapDetectNode(shared_state))
    graph.add_node('compile_report', CompileReportNode(shared_state))

    # 设置入口
    graph.start_node('decompose')

    # 固定边
    graph.add_edge('decompose', 'search')
    graph.add_edge('search', 'analyze')
    graph.add_edge('analyze', 'gap_detect')

    # 条件边：gap_detect → search（循环）或 compile_report（结束）
    graph.add_conditional_edges('gap_detect', make_router(shared_state))

    # 出口
    graph.add_edge('compile_report', END)

    return graph


def create_research_app(initial_state: dict):
    """创建可执行图实例（每次请求创建新的，避免状态污染）

    Returns:
        (compiled_graph, shared_state, session)
        - compiled_graph: 编译后的 PregelGraph，调用 .invoke() 执行
        - shared_state: 共享状态 dict，执行后从中读取结果
        - session: WorkflowSession 实例
    """
    # 拷贝初始状态，避免修改调用方的 dict
    shared_state = dict(initial_state)

    graph = build_research_graph(shared_state)
    session = WorkflowSession()
    compiled = graph.compile(session)

    return compiled, shared_state, session
