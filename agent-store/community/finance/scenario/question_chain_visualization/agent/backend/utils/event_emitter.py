"""SSE 事件发射器 —— 将研究进度实时推送给前端

使用 sse-starlette 的 EventSourceResponse，它要求 yield dict 而非字符串，
这样才能正确识别 event 和 data 字段。
"""
import asyncio
import json
from models.schemas import ResearchEvent


class SSEManager:
    """管理 SSE 连接和事件广播"""

    def __init__(self):
        self._queues: dict[str, asyncio.Queue] = {}

    def create_session(self) -> str:
        """创建新会话，返回 session_id"""
        import uuid
        sid = str(uuid.uuid4())[:12]
        self._queues[sid] = asyncio.Queue()
        return sid

    def remove_session(self, sid: str):
        """移除会话"""
        self._queues.pop(sid, None)

    async def emit(self, sid: str, event: ResearchEvent):
        """向指定会话发送事件"""
        queue = self._queues.get(sid)
        if queue:
            await queue.put(event)

    async def stream(self, sid: str):
        """SSE 生成器，产出 dict 供 EventSourceResponse 解析"""
        queue = self._queues.get(sid)
        if not queue:
            yield {
                'event': 'session_not_found',
                'data': json.dumps({'session': sid, 'error': 'session not found'}),
            }
            return

        while True:
            try:
                event: ResearchEvent = await asyncio.wait_for(queue.get(), timeout=30.0)
                # 必须 yield dict，且 data 必须是 JSON 字符串
                # sse-starlette 对 dict 调用 str() 会得到 Python repr（单引号），
                # 导致前端 JSON.parse 失败。所以先手动 json.dumps。
                yield {
                    'event': event.event_type,
                    'data': json.dumps(event.data, ensure_ascii=False, default=str)
                }
                if event.event_type == 'done':
                    return
            except asyncio.TimeoutError:
                yield {'event': 'ping', 'data': json.dumps({})}


# 全局单例
sse_manager = SSEManager()
