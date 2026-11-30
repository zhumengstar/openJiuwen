# 接入本地智能体框架

把跑在同一进程里的异构框架托管到 agent-runtime 时读这一篇。先读 `doc/features/local-framework-adapters.md`。

## 1. 前置条件

- 已按 `doc/guides/getting-started.md` 装好包
- 你的框架能以「给一个请求、产出一串事件」的形态被调用

## 2. 实现执行契约

```python
from agent_runtime.domain.result import QueryChunk


class MyHandler:
    async def stream_query(self, request):
        """流式执行：把框架的事件映射成结果块。"""
        async for event in my_framework.run(request.query):
            chunk = self._to_chunk(event)
            if chunk is not None:
                yield chunk

    async def query(self, request):
        """非流式执行。"""
        ...

    async def start(self) -> None:
        """启动期钩子；不需要就留空实现。"""

    async def stop(self) -> None:
        """关停期钩子。"""

    async def clear_session(self, conversation_id: str) -> None:
        """清会话态。"""
```

## 3. 映射事件

按**事件名**判类型，不要按框架内部标记——标记是框架私有的，会随版本变。

| 框架事件 | 映射成 |
|---|---|
| 最终回答 | 终答块 |
| 中间输出 | 内容块 |
| 要求补充输入 | 中断块 |
| 执行出错 | 错误块 |

## 4. 让异常传播

框架抛异常时**不要吞掉**。收成错误块或让它传播，两者都行；静默返回空会让调用方以为执行成功而结果为空。

## 5. 不要在处理器里碰协议类型

处理器收到的是框架无关的执行上下文，产出的是结果块。**A2A 类型、HTTP 类型都不该出现在这一层**——它们由入口层处理。

## 6. 装配

```python
from agent_runtime.bootstrap.a2a_app import create_a2a_app

app = create_a2a_app(MyHandler())
```

## 7. 验证

按 `doc/guides/getting-started.md` 的验证段发一次请求，确认结果块流按预期到达。

## 8. 排障

| 现象 | 多半是 |
|---|---|
| 流式只有一帧 | 事件映射把中间输出也判成了终答 |
| 中断后续接开了新 Task | 续接请求没带同一个会话标识 |
| 结果为空但无错 | 框架异常被吞掉了，看第 4 节 |

## 9. 相关文档

- 特性说明见 `doc/features/local-framework-adapters.md`
- 入门见 `doc/guides/getting-started.md`
