/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { createAgentClient, type AgentClientOptions } from '../../src/index.js';
import type { FakeServer } from './fake-server.js';

/** 默认直连 Runtime；调用方可显式覆盖任何客户端选项。 */
export function runtimeClient(server: FakeServer, options: Partial<AgentClientOptions> = {}) {
    return createAgentClient({ endpoint: { kind: 'RUNTIME', url: 'http://runtime.local' },
        conversationId: 'conv-1', fetch: server.fetch as typeof fetch, ...options });
}

/** 默认经过 Gateway，保留原测试使用的 URL 和会话 ID。 */
export function gatewayClient(server: FakeServer, options: Partial<AgentClientOptions> = {}) {
    return runtimeClient(server, { endpoint: { kind: 'GATEWAY', url: 'http://gw.local/' }, ...options });
}

export function collect<T>(events: T[]): (event: T) => void {
    return event => events.push(event);
}

export const userInput = { kind: 'user_input', toolCallId: 'ask', message: 'Continue?' };
