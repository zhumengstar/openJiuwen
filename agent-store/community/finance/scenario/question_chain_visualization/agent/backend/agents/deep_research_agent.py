"""DeepResearchAgent — 将 PregelGraph 深度研究工作流封装为 openjiuwen Agent

提供 invoke（批量执行）和 stream（流式执行）两种调用方式，
内部复用 research_graph.py 的 create_research_app 逻辑。
"""
import asyncio
import logging
from typing import Any, AsyncIterator, Optional

from openjiuwen.core.common.constants.constant import INPUTS_KEY, CONFIG_KEY
from openjiuwen.core.single_agent import BaseAgent, AgentCard
from openjiuwen.core.session.session import Session

from config import config
from models.schemas import ResearchEvent
from research_graph import create_research_app

logger = logging.getLogger(__name__)


def _build_initial_state(topic: str, max_depth: int = None,
                         max_iterations: int = None,
                         max_search_count: int = None,
                         max_gap_nodes: int = None,
                         search_scope: str = None,
                         overrides: dict = None, _emit=None) -> dict:
    """构建研究工作流初始状态，请求参数优先于 configure 和全局配置"""
    overrides = {
        str(key).lower(): value
        for key, value in (overrides or {}).items()
    }

    def _resolve(key: str, value, default):
        """按 inputs > configure > config 顺序解析非 None 值"""
        if value is not None:
            return value
        override = overrides.get(key)
        return override if override is not None else default

    return {
        'topic': topic,
        'max_depth': _resolve('max_depth', max_depth, config.get('MAX_DEPTH', 3)),
        'max_iterations': _resolve(
            'max_iterations', max_iterations, config.get('MAX_ITERATIONS', 10)
        ),
        'max_search_count': _resolve(
            'max_search_count', max_search_count, config.get('MAX_SEARCH_COUNT', 50)
        ),
        'max_gap_nodes': _resolve(
            'max_gap_nodes', max_gap_nodes, config.get('MAX_GAP_NODES', 4)
        ),
        'search_scope': _resolve(
            'search_scope', search_scope, config.get('SEARCH_SCOPE', 'web')
        ),
        'nodes': [],
        'pending_nodes': [],
        'processed_count': 0,
        'search_count': 0,
        'llm_call_count': 0,
        'estimated_tokens': 0,
        'tavily_error_count': 0,
        'tavily_disabled': False,
        'fallback_gap_used': False,
        'gap_attempts': {},
        'fallback_nodes': [],
        'ddg_disabled': True,
        'report': None,
        '_emit': _emit,
    }


def _parse_inputs(inputs: Any) -> tuple[str, dict]:
    """解析 Agent 输入，返回 (topic, extra_params)"""
    if isinstance(inputs, str):
        return inputs, {}
    if isinstance(inputs, dict):
        # 请求参数统一转为小写，兼容不同键名大小写
        params = {str(key).lower(): value for key, value in inputs.items()}
        topic = params.get('topic') or params.get('query') or params.get('input', '')
        if not topic:
            raise ValueError('inputs 中缺少 topic/query/input 字段')
        return topic, params
    raise ValueError(f'不支持的 inputs 类型: {type(inputs)}，期望 str 或 dict')


def _extract_result(shared_state: dict) -> dict:
    """从 shared_state 提取最终结果"""
    report = shared_state.get('report') or {}
    nodes = shared_state.get('nodes', [])
    # 按 id 去重，保留最新状态
    seen_ids = set()
    unique_nodes = []
    for node in reversed(nodes):
        node_id = node.id if hasattr(node, 'id') else node.get('id', '')
        if node_id not in seen_ids:
            seen_ids.add(node_id)
            unique_nodes.append(node)
    unique_nodes.reverse()

    return {
        'title': report.get('title', '') if isinstance(report, dict) else '',
        'content': report.get('content', '') if isinstance(report, dict) else (report or ''),
        'summary': report.get('summary', '') if isinstance(report, dict) else '',
        'nodes': [n.model_dump(mode='json') if hasattr(n, 'model_dump') else n
                  for n in unique_nodes],
        'metrics': {
            'search_count': shared_state.get('search_count', 0),
            'llm_call_count': shared_state.get('llm_call_count', 0),
            'estimated_tokens': shared_state.get('estimated_tokens', 0),
        },
    }


class DeepResearchAgent(BaseAgent):
    """深度研究 Agent — 封装 PregelGraph 工作流为可调用 Agent

    通过 invoke 执行完整研究流程并返回报告 + 问题链，
    通过 stream 流式产出研究过程中的事件。
    """

    def __init__(self, card: AgentCard = None):
        if card is None:
            card = AgentCard(
                id='deep_research',
                name='深度研究Agent',
                description='输入研究话题，自动拆解、搜索、分析、生成结构化研究报告',
            )
        super().__init__(card)
        self._config = {}

    def configure(self, config_dict: dict) -> 'DeepResearchAgent':
        """配置 Agent 参数（覆盖 config.py 中的默认值）"""
        self._config = config_dict or {}
        return self

    async def invoke(self, inputs: Any,
                     session: Optional[Session] = None) -> Any:
        """执行完整研究流程，返回报告 + 问题链

        Args:
            inputs: str（话题）或 dict（含 topic/max_depth/max_iterations）
            session: openjiuwen Session（可选，不影响内部工作流）

        Returns:
            dict: {title, content, summary, nodes, metrics}
        """
        topic, params = _parse_inputs(inputs)
        logger.info(f'[DeepResearchAgent] invoke 开始: topic={topic[:40]}')

        state = _build_initial_state(
            topic,
            max_depth=params.get('max_depth'),
            max_iterations=params.get('max_iterations'),
            max_search_count=params.get('max_search_count'),
            max_gap_nodes=params.get('max_gap_nodes'),
            search_scope=params.get('search_scope'),
            overrides=self._config,
        )

        compiled, shared_state, wf_session = create_research_app(state)
        await compiled.invoke({INPUTS_KEY: {}, CONFIG_KEY: None}, wf_session)

        result = _extract_result(shared_state)
        logger.info(f'[DeepResearchAgent] invoke 完成: '
                    f'{len(result["nodes"])} 个节点, '
                    f'{result["metrics"]["search_count"]} 次搜索')
        return result

    async def stream(self, inputs: Any,
                     session: Optional[Session] = None,
                     stream_modes=None) -> AsyncIterator[Any]:
        """流式执行，yield 研究过程中的事件

        通过 _emit 回调将工作流事件桥接为 async generator 输出。

        Args:
            inputs: str（话题）或 dict（含 topic/max_depth/max_iterations）
            session: openjiuwen Session（可选）
            stream_modes: 流模式（忽略，使用默认）

        Yields:
            dict: {event_type, data} — node_update/progress/report/error
        """
        topic, params = _parse_inputs(inputs)
        logger.info(f'[DeepResearchAgent] stream 开始: topic={topic[:40]}')

        # 用 asyncio.Queue 桥接 _emit 回调到 async generator
        event_queue: asyncio.Queue = asyncio.Queue()

        async def _emit_to_queue(event: ResearchEvent):
            """将 ResearchEvent 转为 plain dict 入队列"""
            await event_queue.put({
                'event_type': event.event_type,
                'data': event.data,
            })

        state = _build_initial_state(
            topic,
            max_depth=params.get('max_depth'),
            max_iterations=params.get('max_iterations'),
            max_search_count=params.get('max_search_count'),
            max_gap_nodes=params.get('max_gap_nodes'),
            search_scope=params.get('search_scope'),
            overrides=self._config,
            _emit=_emit_to_queue,
        )

        # 在后台任务中执行工作流
        async def _run():
            try:
                compiled, shared_state, wf_session = create_research_app(state)
                await compiled.invoke({INPUTS_KEY: {}, CONFIG_KEY: None}, wf_session)
                result = _extract_result(shared_state)
                await event_queue.put({'event_type': 'done', 'data': result})
            except Exception as e:
                logger.error(f'[DeepResearchAgent] stream 异常: {e}', exc_info=True)
                await event_queue.put({
                    'event_type': 'error',
                    'data': {'message': f'{type(e).__name__}: {str(e)}'},
                })

        task = asyncio.create_task(_run())

        try:
            while True:
                event = await event_queue.get()
                yield event
                if event['event_type'] in ('done', 'error'):
                    break
        finally:
            if not task.done():
                task.cancel()
                try:
                    await task
                except asyncio.CancelledError:
                    pass
            logger.info('[DeepResearchAgent] stream 结束')
