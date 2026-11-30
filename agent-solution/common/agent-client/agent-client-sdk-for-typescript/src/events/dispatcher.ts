/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ClientEvent } from '../api/types.js';
import { thrownMessage } from '../platform/values.js';

/** 去掉公共字段的事件体。 */
export type EventBody = ClientEvent extends infer E
    ? E extends ClientEvent ? Omit<E, 'invocationRef' | 'seq' | 'at'> : never : never;

type Listener = (event: ClientEvent) => void;

/**
 * 单个调用的事件派发：状态提交后于同一个微任务按注册顺序同步派发。
 */
export class EventDispatcher {
    private readonly listeners = new Map<Listener, number>();
    private queue: ClientEvent[] = [];
    private scheduled = false;
    private seq = 0;

    constructor(private readonly invocationRef: string, private readonly now: () => number) {
    }

    /** 排队一个事件，在下一个微任务派发。 */
    emit(body: EventBody): void {
        this.queue.push(this.stamp(body));
        if (!this.scheduled) {
            this.scheduled = true;
            queueMicrotask(() => this.flush());
        }
    }

    /** 注册 listener，并只向它同步补发初始事件。返回退订函数。 */
    subscribe(listener: Listener, initial: readonly EventBody[]): () => void {
        // 先给整批初始事件编号，再回调；回调里可能再次 emit 或订阅。
        const events = initial.map((body) => this.stamp(body));
        const boundary = this.seq;
        this.listeners.set(listener, boundary);
        for (const event of events) {
            if (this.listeners.get(listener) !== boundary) {
                break;
            }
            this.deliver(listener, event);
        }
        return () => {
            if (this.listeners.get(listener) === boundary) {
                this.listeners.delete(listener);
            }
        };
    }

    /** 移除全部 listener 与未派发事件。 */
    clear(): void {
        this.listeners.clear();
        this.queue = [];
    }

    private stamp(body: EventBody): ClientEvent {
        return Object.freeze({ ...body, invocationRef: this.invocationRef, seq: ++this.seq, at: this.now() }) as
            ClientEvent;
    }

    private flush(): void {
        this.scheduled = false;
        const batch = this.queue;
        this.queue = [];
        for (const event of batch) {
            for (const [listener, boundary] of [...this.listeners]) {
                if (event.seq > boundary && this.listeners.get(listener) === boundary) {
                    this.deliver(listener, event);
                }
            }
        }
    }

    private deliver(listener: Listener, event: ClientEvent): void {
        try {
            listener(event);
        } catch (thrown) {
            if ('diagnostic' === event.type && 'LISTENER_ERROR' === event.code) {
                return;
            }
            this.emit({ type: 'diagnostic', code: 'LISTENER_ERROR', message: thrownMessage(thrown),
                detail: { eventType: event.type, seq: event.seq } });
        }
    }
}
