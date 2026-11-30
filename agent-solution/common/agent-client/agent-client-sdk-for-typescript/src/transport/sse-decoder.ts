/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError } from '../api/errors.js';
import { utf8Bytes } from '../platform/values.js';

/** 一个 SSE 事件。 */
export interface SseEvent {
    event: string;
    data: string;
    id?: string;
}

/** 解码结果接收方。 */
export interface SseSink {
    onEvent(event: SseEvent): void;
    onComment(text: string): void;
}

/**
 * SSE 增量解码：支持注释帧、id、多行 data、CR / LF / CRLF 行尾、跨块 UTF-8。
 */
export class SseDecoder {
    private readonly decoder = new TextDecoder('utf-8');
    private buffer = '';
    private skipLeadingLf = false;
    private eventName = '';
    private dataLines: string[] = [];
    private eventId: string | undefined;
    private eventBytes = 0;

    /**
     * 构造解码器。
     *
     * @param sink 事件接收方
     * @param maxEventBytes 单个事件 data 的字节上限
     */
    constructor(private readonly sink: SseSink, private readonly maxEventBytes: number) {
    }

    /**
     * 输入一块字节。
     *
     * @param chunk 字节块
     */
    push(chunk: Uint8Array): void {
        this.consume(this.decoder.decode(chunk, { stream: true }));
    }

    /** 输入结束；末尾未以空行结束的事件仍按完整事件派发。 */
    end(): void {
        this.consume(this.decoder.decode());
        if ('' !== this.buffer) {
            this.processLine(this.buffer);
            this.buffer = '';
        }
        this.dispatch();
    }

    private consume(text: string): void {
        let input = text;
        if (this.skipLeadingLf && input.startsWith('\n')) {
            input = input.slice(1);
        }
        this.skipLeadingLf = false;
        this.buffer += input;
        let start = 0;
        for (let i = 0; i < this.buffer.length; i++) {
            const ch = this.buffer.charCodeAt(i);
            if (10 !== ch && 13 !== ch) {
                continue;
            }
            this.processLine(this.buffer.slice(start, i));
            if (13 === ch && i + 1 < this.buffer.length && 10 === this.buffer.charCodeAt(i + 1)) {
                i++;
            } else if (13 === ch && i + 1 === this.buffer.length) {
                this.skipLeadingLf = true;
            } else {
                this.skipLeadingLf = false;
            }
            start = i + 1;
        }
        this.buffer = this.buffer.slice(start);
        if (utf8Bytes(this.buffer) > this.maxEventBytes) {
            throw tooLarge(this.maxEventBytes);
        }
    }

    private processLine(line: string): void {
        if ('' === line) {
            this.dispatch();
            return;
        }
        if (line.startsWith(':')) {
            this.sink.onComment(line.slice(1));
            return;
        }
        const colon = line.indexOf(':');
        const field = -1 === colon ? line : line.slice(0, colon);
        let value = -1 === colon ? '' : line.slice(colon + 1);
        if (value.startsWith(' ')) {
            value = value.slice(1);
        }
        this.applyField(field, value);
    }

    private applyField(field: string, value: string): void {
        if ('data' === field) {
            this.eventBytes += utf8Bytes(value) + 1;
            if (this.eventBytes > this.maxEventBytes) {
                throw tooLarge(this.maxEventBytes);
            }
            this.dataLines.push(value);
        } else if ('event' === field) {
            this.eventName = value;
        } else if ('id' === field && !value.includes('\u0000')) {
            this.eventId = value;
        } else {
            return;
        }
    }

    private dispatch(): void {
        if (0 < this.dataLines.length) {
            const event: SseEvent = { event: '' === this.eventName ? 'message' : this.eventName,
                data: this.dataLines.join('\n') };
            if (undefined !== this.eventId) {
                event.id = this.eventId;
            }
            this.sink.onEvent(event);
        }
        this.eventName = '';
        this.dataLines = [];
        this.eventId = undefined;
        this.eventBytes = 0;
    }
}

function tooLarge(limit: number): Error {
    return agentError('RESOURCE_LIMIT', `SSE event exceeds ${limit} bytes`);
}
