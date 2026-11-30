import { useRef, useCallback } from 'react';

// EventSource 默认无限重连；连续失败达到上限后主动放弃，避免界面永久卡在“运行中”
const MAX_SSE_RETRIES = 5;

/**
 * SSE (Server-Sent Events) Hook
 * 连接到后端 /api/research/stream/{sessionId} 接收实时事件
 */
export default function useSSE(onEvent) {
    const eventSourceRef = useRef(null);
    const activeSessionIdRef = useRef(null);
    const onEventRef = useRef(onEvent);
    onEventRef.current = onEvent;

    const connect = useCallback((sessionId) => {
        // 断开旧连接
        if (eventSourceRef.current) {
            eventSourceRef.current.close();
        }

        activeSessionIdRef.current = sessionId;
        const url = `/api/research/stream/${sessionId}`;
        const es = new EventSource(url);
        eventSourceRef.current = es;

        let retries = 0;
        let finished = false;

        const cleanup = () => {
            es.close();
            if (eventSourceRef.current === es) {
                eventSourceRef.current = null;
                activeSessionIdRef.current = null;
            }
        };

        // 监听各类事件，done 由后端在数据库收尾后发送
        const eventTypes = [
            'node_update', 'progress', 'report', 'error', 'ping',
            'tavily_key_error', 'done', 'session_not_found',
        ];
        for (const type of eventTypes) {
            es.addEventListener(type, (e) => {
                try {
                    const data = JSON.parse(e.data);
                    // 使用本次连接的固定 sessionId，避免旧连接事件串入新任务
                    onEventRef.current?.(type, data, { sessionId });
                } catch {
                    // ignore parse errors
                }

                if (type === 'done' || type === 'session_not_found') {
                    finished = true;
                    cleanup();
                }
            });
        }

        es.onopen = () => {
            // 旧连接或已结束的连接不再影响当前视图
            if (finished || eventSourceRef.current !== es) return;
            retries = 0;
            onEventRef.current?.('sse_open', {}, { sessionId });
        };

        es.onerror = () => {
            // 正常收尾、主动切换任务时不视为连接故障
            if (finished || eventSourceRef.current !== es) return;

            retries += 1;
            if (retries >= MAX_SSE_RETRIES) {
                finished = true;
                cleanup();
                onEventRef.current?.('sse_failed', { retries }, { sessionId });
                return;
            }
            onEventRef.current?.('sse_error', { retries }, { sessionId });
        };
    }, []);

    const disconnect = useCallback(() => {
        if (eventSourceRef.current) {
            eventSourceRef.current.close();
            eventSourceRef.current = null;
        }
        activeSessionIdRef.current = null;
    }, []);

    return { connect, disconnect };
}
