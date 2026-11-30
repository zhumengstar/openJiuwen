/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/** 记录下来的一次请求。 */
export interface RecordedRequest {
    id: string;
    method: string;
    params: Record<string, any>;
    headers: Record<string, string>;
    signal: AbortSignal;
    body: string;
}

/** 脚本化的响应。 */
export type Reply = (request: RecordedRequest) => Response | Promise<Response>;

/** 可编排的假后端，按请求顺序消费响应脚本。 */
export class FakeServer {
    readonly requests: RecordedRequest[] = [];
    private readonly replies: Reply[] = [];

    readonly fetch = async (_url: unknown, init?: RequestInit): Promise<Response> => {
        const body = String(init?.body ?? '');
        const parsed = JSON.parse(body);
        const request: RecordedRequest = {
            id: parsed.id,
            method: parsed.method,
            params: parsed.params,
            headers: { ...(init?.headers as Record<string, string>) },
            signal: init?.signal as AbortSignal,
            body,
        };
        this.requests.push(request);
        const reply = this.replies.shift();
        if (undefined === reply) {
            throw new Error(`no reply scripted for ${request.method}`);
        }
        return reply(request);
    };

    /** 追加响应脚本。 */
    reply(...replies: Reply[]): this {
        this.replies.push(...replies);
        return this;
    }

    /** 某方法的请求。 */
    calls(method: string): RecordedRequest[] {
        return this.requests.filter((request) => request.method === method);
    }

    /** 未消费的脚本数。 */
    remaining(): number {
        return this.replies.length;
    }
}

function envelope(request: RecordedRequest, result: unknown): string {
    return JSON.stringify({ jsonrpc: '2.0', id: request.id, result });
}

/** 一元 JSON 结果。 */
export function json(result: unknown): Reply {
    return (request) => new Response(envelope(request, result), {
        status: 200, headers: { 'content-type': 'application/json' } });
}

/** JSON-RPC error 结果（HTTP 200）。 */
export function rpcError(code: number, message: string, data?: unknown): Reply {
    return (request) => new Response(JSON.stringify({ jsonrpc: '2.0', id: request.id, error: { code, message, data } }),
        { status: 200, headers: { 'content-type': 'application/json' } });
}

/** HTTP 错误。 */
export function http(status: number, body: unknown = {}): Reply {
    return () => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
}

/** 网络错误。 */
export function networkError(): Reply {
    return () => Promise.reject(new TypeError('fetch failed'));
}

/** 一直挂起直到被 abort。 */
export function hang(): Reply {
    return (request) => new Promise<Response>((_resolve, reject) => {
        request.signal.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
    });
}

/** SSE 流；results 依次作为 event: jsonrpc 发出；openEnded 时流不结束（直到 abort）。 */
export function sse(results: unknown[], options: { openEnded?: boolean; failAfter?: boolean } = {}): Reply {
    return (request) => {
        const encoder = new TextEncoder();
        const chunks = results.map((result) => encoder.encode(`event: jsonrpc\ndata: ${envelope(request, result)}\n\n`));
        const stream = new ReadableStream<Uint8Array>({
            pull(controller) {
                const chunk = chunks.shift();
                if (undefined !== chunk) {
                    controller.enqueue(chunk);
                } else if (options.failAfter) {
                    controller.error(new TypeError('connection reset'));
                } else if (options.openEnded) {
                    request.signal.addEventListener('abort', () => controller.error(new DOMException('aborted',
                        'AbortError')));
                    return new Promise<void>(() => undefined);
                } else {
                    controller.close();
                }
                return undefined;
            },
        }, { highWaterMark: 0 });
        return new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } });
    };
}

/** client_tool 中断。 */
export function clientTool(toolCallId: string, toolName: string, args: Record<string, unknown> = {}): unknown {
    return { kind: 'client_tool', toolCallId, toolName, arguments: args };
}

/** 状态节点。 */
export function status(state: string, text?: string, interrupt?: unknown): Record<string, unknown> {
    const node: Record<string, unknown> = { state };
    if (undefined !== text || undefined !== interrupt) {
        const message: Record<string, unknown> = { role: 'ROLE_AGENT', messageId: 'status-msg',
            parts: undefined === text ? [] : [{ text }] };
        if (undefined !== interrupt) {
            message.metadata = { _interrupt: interrupt };
        }
        node.message = message;
    }
    return node;
}

/** Task 结果。 */
export function task(id: string, state: string, options: { text?: string; interrupt?: unknown;
    artifacts?: unknown[] } = {}): Record<string, unknown> {
    const node: Record<string, unknown> = { id, contextId: 'conv-1', status: status(state, options.text,
        options.interrupt) };
    if (undefined !== options.artifacts) {
        node.artifacts = options.artifacts;
    }
    return { task: node };
}

/** statusUpdate 结果。 */
export function statusUpdate(taskId: string, state: string, text?: string, interrupt?: unknown): unknown {
    return { statusUpdate: { taskId, contextId: 'conv-1', status: status(state, text, interrupt) } };
}

/** artifactUpdate 结果。 */
export function artifactUpdate(taskId: string, artifact: Record<string, unknown>, append = false,
    lastChunk = false): unknown {
    return { artifactUpdate: { taskId, contextId: 'conv-1', artifact, append, lastChunk } };
}

/** 护栏确认中断。 */
export function confirmation(toolCallId: string, toolName = 'shell', actions = ['allow', 'reject']): unknown {
    return {
        kind: 'tool_permission_ask',
        toolCallId,
        toolName,
        context: {
            _interrupt_kind: 'tool_permission_ask',
            guardrail_ask: {
                command_summary: 'rm -rf /tmp/x',
                matched_rules: [{ id: 'r1', source: 'builtin' }],
                file_guard_hits: [],
                decision: 'ask',
                risk_hint: 'high',
                actions,
            },
        },
    };
}
