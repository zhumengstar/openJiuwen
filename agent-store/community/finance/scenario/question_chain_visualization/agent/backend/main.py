"""FastAPI 服务入口 —— 提供 REST API 和 SSE 实时推送"""
from __future__ import annotations
import asyncio
import json
import uuid
import logging
import logging.handlers
import traceback
import sys
import io
import os
from urllib.parse import quote
from contextlib import asynccontextmanager
from datetime import datetime, timezone

from config import config, get_config

# 日志目录
LOG_DIR = os.path.join(os.path.dirname(__file__), 'logs')
os.makedirs(LOG_DIR, exist_ok=True)

LOG_FILE: str | None = None


class FlushRotatingFileHandler(logging.handlers.RotatingFileHandler):
    """每次写入后立即 flush 到磁盘，避免日志滞留内存缓冲区"""

    def emit(self, record: logging.LogRecord) -> None:
        super().emit(record)
        self.flush()


def setup_logging() -> None:
    """配置日志：文件 + 控制台，只在 worker 进程调用一次"""
    global LOG_FILE

    root_logger = logging.getLogger()

    # 防御：如果当前进程已配置过 FlushRotatingFileHandler，跳过
    if any(isinstance(h, FlushRotatingFileHandler) for h in root_logger.handlers):
        return

    timestamp = datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')
    LOG_FILE = os.path.join(LOG_DIR, f'app_{timestamp}.log')

    log_format = '%(asctime)s [%(levelname)s] %(name)s: %(message)s'
    formatter = logging.Formatter(log_format)

    # 文件处理器 —— UTF-8 编码，每次写入后自动 flush
    file_handler = FlushRotatingFileHandler(
        LOG_FILE,
        maxBytes=10 * 1024 * 1024,
        backupCount=5,
        encoding='utf-8',
    )
    file_handler.setFormatter(formatter)

    # 控制台处理器 —— 终端也能看到详细日志
    console_handler = logging.StreamHandler(sys.stdout)
    console_handler.setFormatter(formatter)

    root_logger.setLevel(logging.DEBUG)
    root_logger.addHandler(file_handler)
    root_logger.addHandler(console_handler)


# 降低第三方库的日志级别，避免淹没业务日志
logging.getLogger('httpx').setLevel(logging.WARNING)
logging.getLogger('httpcore').setLevel(logging.WARNING)
logging.getLogger('openai._base_client').setLevel(logging.WARNING)
logging.getLogger('sse_starlette.sse').setLevel(logging.WARNING)

logger = logging.getLogger(__name__)

from fastapi import FastAPI, Request, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, StreamingResponse
from sse_starlette.sse import EventSourceResponse

from models.schemas import ResearchRequest, ResearchEvent, ExtendRequest, ExportRequest
from research_graph import create_research_app, ResearchState
from openjiuwen.core.common.constants.constant import INPUTS_KEY, CONFIG_KEY
from utils.event_emitter import sse_manager
from utils.exporters import export_md, export_html, export_pdf, export_docx
from agents.searcher import search_web, SearchOptions, SEARCH_SCOPES
from agents.analyzer import analyze_results
import database


@asynccontextmanager
async def lifespan(application: FastAPI):
    """应用生命周期：启动时配置日志和数据库（仅在 worker 进程中执行）"""
    setup_logging()
    database.init_db()
    logger.info('=== [LIFESPAN] 日志配置完成，数据库初始化完成，服务启动 ===')
    # 初始化 openjiuwen Agent Store（注册 Agent + Tools）
    try:
        from agent_store import init_agent_store
        await init_agent_store()
    except Exception as e:
        logger.warning(f'[LIFESPAN] Agent Store 初始化失败（不影响现有功能）: {e}')
    yield
    logger.info('=== [LIFESPAN] 服务关闭 ===')


app = FastAPI(title='Deep Research', version='1.0.0', lifespan=lifespan)

# CORS 允许来源：通过环境变量 CORS_ORIGINS 配置（逗号分隔），默认仅本地开发地址
_CORS_ORIGINS_ENV = os.getenv('CORS_ORIGINS', '')
if _CORS_ORIGINS_ENV.strip() == '*':
    _CORS_ALLOW_ORIGINS = ['*']
    _CORS_ALLOW_CREDENTIALS = False  # 通配符来源下禁止携带凭证
else:
    _CORS_ALLOW_ORIGINS = [
        origin.strip()
        for origin in _CORS_ORIGINS_ENV.split(',')
        if origin.strip()
    ] or ['http://localhost:5173', 'http://127.0.0.1:5173',
          'http://localhost:8000', 'http://127.0.0.1:8000']
    _CORS_ALLOW_CREDENTIALS = True

app.add_middleware(
    CORSMiddleware,
    allow_origins=_CORS_ALLOW_ORIGINS,
    allow_credentials=_CORS_ALLOW_CREDENTIALS,
    allow_methods=['*'],
    allow_headers=['*'],
)

# 记录正在运行的研究后台任务：session_id -> asyncio.Task
research_tasks: dict[str, asyncio.Task] = {}


@app.post('/api/research/start')
async def start_research(req: ResearchRequest):
    """启动深度研究任务"""
    sid = sse_manager.create_session()
    task_id = str(uuid.uuid4())
    logger.info(f'=== [START] 新研究启动: session={sid}, task={task_id} ===')

    # 创建数据库任务记录
    database.create_task(task_id, req.topic, {
        'max_depth': req.max_depth,
        'max_iterations': req.max_iterations,
        'search_scope': req.search_scope,
    })

    event_count = {'value': 0}
    report_cache = {'data': None}

    async def on_event(event: ResearchEvent):
        event_count['value'] += 1
        count = event_count['value']
        logger.info(f'>>> [EMIT #{count}] type={event.event_type}')
        # 缓存 report 事件数据，防止 ainvoke 返回的 state 中 report 字段丢失
        if event.event_type == 'report' and event.data:
            report_cache['data'] = event.data
            logger.info(f'[EMIT #{count}] report 数据已缓存')
        try:
            await sse_manager.emit(sid, event)
            logger.info(f'<<< [EMIT #{count}] 已入队列')
        except Exception as e:
            logger.error(f'!!! [EMIT #{count}] 入队列失败: {e}')

    initial_state: ResearchState = {
        'topic': req.topic,
        'max_depth': req.max_depth,
        'max_iterations': req.max_iterations,
        'search_scope': req.search_scope,
        'max_search_count': config.get('MAX_SEARCH_COUNT', 50),
        'max_gap_nodes': config.get('MAX_GAP_NODES', 4),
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
        'ddg_disabled': True,  # 默认禁用 DDG，避免国内网络长时间 ConnectTimeout
        'report': None,
        '_emit': on_event
    }

    thread_id = str(uuid.uuid4())
    task = asyncio.create_task(_run_research(initial_state, thread_id, sid, task_id, report_cache))
    research_tasks[sid] = task
    return JSONResponse({'session_id': sid, 'thread_id': thread_id, 'task_id': task_id})


async def _run_research(state: ResearchState, thread_id: str, sid: str, task_id: str, report_cache: dict):
    """后台执行研究工作流，并统一处理数据库和 SSE 终态。"""
    logger.info(f'=== [RUN] 后台任务开始 thread={thread_id}, task={task_id} ===')
    cb = state.get('_emit')
    logger.info(f'[RUN] _emit 存在: {cb is not None}')

    terminal_status = 'failed'
    result: dict = {}

    try:
        await cb(ResearchEvent(event_type='progress', data={
            'message': '研究任务已启动，正在初始化...',
            'stage': 'init'
        }))
        compiled, shared_state, session = create_research_app(state)
        # 尽早保留共享状态，取消时也能保存已产生的部分结果
        result = shared_state
        logger.info(f'[RUN] 调用 compiled.invoke... thread={thread_id}')
        await compiled.invoke({INPUTS_KEY: {}, CONFIG_KEY: None}, session)
        terminal_status = 'completed'
        logger.info(f'[RUN] invoke 完成! 返回 {len(result.get("nodes", []))} 个节点')
    except asyncio.CancelledError:
        terminal_status = 'cancelled'
        logger.warning(f'[RUN] 任务被取消: task={task_id}, session={sid}')
        try:
            await cb(ResearchEvent(event_type='error', data={'message': '任务已取消'}))
        except Exception as e:
            logger.debug('[RUN] 取消事件发送失败: %s', e)
        raise
    except Exception as e:
        terminal_status = 'failed'
        logger.error(f'[!!!] ainvoke 异常: {type(e).__name__}: {e}', exc_info=True)
        try:
            await cb(ResearchEvent(event_type='error', data={
                'message': f'{type(e).__name__}: {str(e)}'
            }))
        except Exception as cb_err:
            logger.debug('[RUN] 错误事件发送失败: %s', cb_err)
    finally:
        persisted = True
        try:
            nodes = result.get('nodes', [])
            # 同一 id 可能出现多次，保留最新状态
            seen_ids = set()
            unique_nodes = []
            for node in reversed(nodes):
                if node.id not in seen_ids:
                    seen_ids.add(node.id)
                    unique_nodes.append(node)
            unique_nodes.reverse()

            report_data = report_cache.get('data') or result.get('report')
            database.update_task(
                task_id,
                status=terminal_status,
                completed_at=datetime.now(timezone.utc).isoformat(),
                nodes_json=json.dumps(
                    [n.model_dump(mode='json') for n in unique_nodes],
                    ensure_ascii=False,
                ),
                report_json=json.dumps(report_data, ensure_ascii=False) if report_data else None,
                metrics_json=json.dumps({
                    'search_count': result.get('search_count', 0),
                    'llm_call_count': result.get('llm_call_count', 0),
                    'estimated_tokens': result.get('estimated_tokens', 0)
                }, ensure_ascii=False),
            )
            logger.info(f'[DB] 任务 {task_id} 结果已保存，状态={terminal_status}')
        except Exception as db_err:
            persisted = False
            terminal_status = 'failed'
            logger.error(f'[DB] 保存任务结果失败: {db_err}')

        # done 在数据库收尾后发送，并明确标记是否持久化成功
        try:
            await cb(ResearchEvent(event_type='done', data={
                'status': terminal_status,
                'task_id': task_id,
                'persisted': persisted,
            }))
        except Exception as done_err:
            logger.debug('[RUN] done 事件发送失败: %s', done_err)

        research_tasks.pop(sid, None)
        logger.info(f'=== [RUN] 任务结束, 清理 session {sid} ===')
        sse_manager.remove_session(sid)


@app.get('/api/research/stream/{session_id}')
async def stream_research(session_id: str, request: Request):
    """SSE 端点 —— 必须 yield dict 供 EventSourceResponse 解析"""
    logger.info(f'=== [SSE] 客户端连接 stream/{session_id} ===')

    async def event_generator():
        # yield dict，data 必须是 JSON 字符串
        yield {'event': 'connected', 'data': json.dumps({'session': session_id})}
        logger.info('[SSE] connected 事件已发送')

        msg_count = 0
        try:
            async for item in sse_manager.stream(session_id):
                msg_count += 1
                if await request.is_disconnected():
                    logger.info(f'[SSE] 客户端断开, 共发送 {msg_count} 条')
                    break
                logger.info(f'[SSE] 转发第 {msg_count} 条: event={item.get("event")}')
                yield item
        except Exception as e:
            logger.error(f'[SSE] 流异常: {e}', exc_info=True)
            yield {'event': 'error', 'data': json.dumps({'error': str(e)})}

    return EventSourceResponse(event_generator())


@app.delete('/api/research/stop/{session_id}')
async def stop_research(session_id: str):
    """停止研究任务，并等待部分结果和终态事件保存完成。"""
    task = research_tasks.get(session_id)
    if task and not task.done():
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass
        logger.info(f'[STOP] 已取消 session={session_id} 的后台任务')
        return JSONResponse({'status': 'cancelled'})

    research_tasks.pop(session_id, None)
    sse_manager.remove_session(session_id)
    return JSONResponse({'status': 'stopped'})


@app.post('/api/research/extend')
async def extend_research(req: ExtendRequest):
    """深入探索终态任务节点，并将结果持久化到原任务。"""
    task = database.get_task(req.task_id)
    if not task:
        raise HTTPException(status_code=404, detail='任务不存在')
    if task.get('status') == 'running':
        raise HTTPException(status_code=409, detail='任务正在运行，完成后才能深入探索')

    try:
        task_config = json.loads(task.get('config_json') or '{}')
    except (TypeError, ValueError):
        task_config = {}
    search_scope = task_config.get('search_scope', 'web')
    if search_scope not in SEARCH_SCOPES:
        search_scope = 'web'

    logger.info(
        f'=== [EXTEND] 任务 {req.task_id} 节点 {req.node_id}，'
        f'范围={search_scope}，问题: {req.question[:40]}... ==='
    )
    try:
        search_results = await search_web(
            req.question,
            options=SearchOptions(search_scope=search_scope),
        )

        async def _fetch_full(r: dict) -> str:
            from agents.searcher import fetch_page_content
            full = await fetch_page_content(r.get('url', ''))
            return full or r.get('snippet', '')

        full_contents = await asyncio.gather(
            *[_fetch_full(r) for r in search_results],
            return_exceptions=True,
        )
        sources = [
            {
                'title': r.get('title', ''),
                'url': r.get('url', ''),
                'snippet': content if not isinstance(content, Exception) else r.get('snippet', ''),
                'relevance_score': r.get('relevance_score', 0.0)
            }
            for r, content in zip(search_results, full_contents)
        ]

        analysis = await analyze_results(req.question, search_results)
        status = 'completed' if analysis.get('is_conclusive') else 'inconclusive'
        updated_node = {
            'id': req.node_id,
            'question': req.question,
            'parent_id': req.parent_id,
            'depth': req.depth,
            'status': status,
            'conclusion': analysis.get('conclusion', ''),
            'sources': sources,
            'knowledge_gap': not analysis.get('is_conclusive', False),
            'gap_description': analysis.get('gap_description', ''),
            'edge_label': req.edge_label
        }
        saved_node = database.update_task_node(req.task_id, updated_node)
        logger.info(f'=== [EXTEND] 节点 {req.node_id} 已保存, 状态: {status} ===')
        return JSONResponse({'success': True, 'node': saved_node})
    except LookupError as e:
        raise HTTPException(status_code=404, detail=str(e)) from e
    except database.TaskRunningError as e:
        raise HTTPException(status_code=409, detail=str(e)) from e
    except Exception as e:
        logger.error(f'[EXTEND] 深入探索失败: {e}', exc_info=True)
        return JSONResponse(
            {'success': False, 'error': str(e)},
            status_code=500,
        )


@app.post('/api/research/export')
async def export_report_endpoint(req: ExportRequest):
    """导出研究报告为指定格式（md / html / pdf / docx）"""
    fmt = req.format
    report = req.report
    logger.info(f'=== [EXPORT] 请求导出格式: {fmt}, 话题: {report.get("topic", "")[:30]} ===')

    try:
        if fmt == 'md':
            content, filename = export_md(report)
            return JSONResponse({'success': True, 'content': content, 'filename': filename})

        if fmt == 'html':
            content, filename = export_html(report)
            return JSONResponse({'success': True, 'content': content, 'filename': filename})

        if fmt == 'pdf':
            content, filename = export_pdf(report)
            encoded_filename = quote(filename, safe='')
            return StreamingResponse(
                io.BytesIO(content),
                media_type='application/pdf',
                headers={'Content-Disposition': f"attachment; filename*=UTF-8''{encoded_filename}"},
            )

        if fmt == 'docx':
            content, filename = export_docx(report)
            encoded_filename = quote(filename, safe='')
            return StreamingResponse(
                io.BytesIO(content),
                media_type='application/vnd.openxmlformats-officedocument.wordprocessingml.document',
                headers={'Content-Disposition': f"attachment; filename*=UTF-8''{encoded_filename}"},
            )

        return JSONResponse({'success': False, 'error': '不支持的格式'}, status_code=400)

    except (ImportError, OSError) as e:
        logger.error(f'[EXPORT] 依赖缺失或库加载失败: {e}')
        return JSONResponse(
            {'success': False, 'error': f'导出依赖缺失: {str(e)}'},
            status_code=400,
        )
    except Exception as e:
        logger.error(f'[EXPORT] 导出失败: {e}', exc_info=True)
        return JSONResponse(
            {'success': False, 'error': f'导出失败: {str(e)}'},
            status_code=500,
        )


@app.get('/api/config')
async def get_config_endpoint():
    """获取当前配置（敏感字段掩蔽）"""
    return JSONResponse(get_config())


@app.post('/api/config/reload')
async def reload_config_endpoint():
    """重新从 .env 加载配置（热生效，无需重启服务）"""
    from config import reload_config
    reload_config()
    logger.info('[CONFIG] 配置已从 .env 重新加载')
    return JSONResponse(get_config())


@app.put('/api/config/update')
async def update_config_endpoint(request: Request):
    """更新配置（热生效，无需重启服务）

    只允许更新非敏感的研究配置项，API 密钥等敏感凭证需通过 .env 文件或环境变量配置。
    """
    from config import update_config
    req_body = await request.json()
    allowed_keys = {'MAX_DEPTH', 'MAX_ITERATIONS', 'MAX_SUB_QUESTIONS', 'SEARCH_RESULTS_PER_QUERY',
                     'MAX_CONCURRENT_SEARCHES', 'MAX_CONCURRENT_ANALYSES',
                     'MAX_SEARCH_COUNT', 'MAX_GAP_NODES',
                     'LLM_MODEL', 'LLM_BASE_URL', 'LLM_TEMPERATURE'}
    updates = {}
    for key, value in req_body.items():
        if key in allowed_keys:
            updates[key] = value
    if not updates:
        return JSONResponse({'error': '没有可更新的配置项'}, status_code=400)
    try:
        result = update_config(updates)
    except ValueError as e:
        return JSONResponse({'error': str(e)}, status_code=400)
    logger.info(f'[CONFIG] 配置更新: {result}')
    return JSONResponse({'updated': result})


@app.get('/api/tavily/usage')
async def get_tavily_usage():
    """查询 Tavily API 额度使用情况"""
    import httpx

    api_key = config.get('TAVILY_API_KEY', '')
    if not api_key:
        return JSONResponse({'error': 'Tavily API Key 未配置'}, status_code=400)

    usage_url = (config.get('TAVILY_USAGE_URL') or '').strip()
    if not usage_url:
        return JSONResponse(
            {'error': '未配置 Tavily 额度查询接口（TAVILY_USAGE_URL）'}, status_code=400
        )

    try:
        async with httpx.AsyncClient(timeout=15.0) as client:
            resp = await client.get(
                usage_url,
                headers={'Authorization': f'Bearer {api_key}'},
            )
            resp.raise_for_status()
            data = resp.json()
    except httpx.HTTPError as e:
        logger.error(f'[TAVILY_USAGE] 请求 Tavily 额度接口失败: {e}')
        return JSONResponse({'error': f'查询 Tavily 额度失败: {e}'}, status_code=500)
    except Exception as e:
        logger.error(f'[TAVILY_USAGE] 解析 Tavily 额度响应失败: {e}')
        return JSONResponse({'error': f'解析 Tavily 额度响应失败: {e}'}, status_code=500)

    account = data.get('account', {})
    used = account.get('plan_usage', 0)
    limit = account.get('plan_limit', 0)
    remaining = max(0, limit - used)
    return JSONResponse({'used': used, 'limit': limit, 'remaining': remaining})


@app.get('/api/tasks')
async def list_tasks_endpoint(limit: int = 50):
    """获取任务列表"""
    return JSONResponse(database.list_tasks(limit))


@app.get('/api/tasks/{task_id}')
async def get_task_endpoint(task_id: str):
    """获取单个任务详情"""
    task = database.get_task(task_id)
    if not task:
        raise HTTPException(status_code=404, detail='任务不存在')
    return JSONResponse(task)


@app.delete('/api/tasks/{task_id}')
async def delete_task_endpoint(task_id: str):
    """删除任务"""
    database.delete_task(task_id)
    return JSONResponse({'success': True})


@app.get('/api/health')
async def health():
    return {'status': 'ok', 'config': get_config()}


@app.post('/api/research/react/start')
async def start_react_research(request: Request):
    """ReActAgent 自主决策模式研究入口

    与 /api/research/start 走固定 PregelGraph 不同，本端点由 LLM 自主决定
    何时调用 topic-decompose/web-search/result-analyze/gap-detect/report-generate。

    请求体：{"topic": "...", "max_iterations": 15}
    返回：{"output": "<markdown 报告>", "result_type": "answer|error"}
    """
    req_body = await request.json()
    topic = (req_body.get('topic') or '').strip()
    if not topic:
        return JSONResponse({'error': '缺少 topic 字段'}, status_code=400)

    try:
        from agents.react_research_agent import create_react_agent
        agent = create_react_agent()
        result = await agent.invoke({'query': topic})
        return JSONResponse(result)
    except ValueError as e:
        logger.warning(f'[REACT] 配置错误: {e}')
        return JSONResponse({'error': str(e)}, status_code=400)
    except Exception as e:
        logger.error(f'[REACT] 研究失败: {e}', exc_info=True)
        return JSONResponse({'error': f'{type(e).__name__}: {str(e)}'}, status_code=500)


if __name__ == '__main__':
    import uvicorn
    # reload 时排除日志、.venv、__pycache__ 等非代码文件，避免写入日志触发重载
    uvicorn.run(
        'main:app',
        host=config['HOST'],
        port=config['PORT'],
        reload=True,

        reload_dirs=['agents', 'models', 'utils', '.'],
        reload_excludes=['logs/*', '.venv/*', '__pycache__/*', '*.log'],
    )
