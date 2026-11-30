/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError } from '../api/errors.js';
import type { AgentClient, InvocationCall } from '../api/types.js';
import { isObject } from '../platform/values.js';
import { AgUiProjection } from './projection.js';
import type { AgUiAdapter, AgUiAdapterOptions, AgUiListener } from './types.js';

/** 创建 STREAMING 展示适配器。订阅在返回调用句柄前建立，无额外网络连接。 */
export function createAgUiAdapter(client: AgentClient, options: AgUiAdapterOptions = {}): AgUiAdapter {
    const settings = { maxProjectionBytes: options.maxProjectionBytes ?? 16 * 1024 * 1024,
        maxEntities: options.maxEntities ?? 4096, onListenerError: options.onListenerError };
    for (const value of [settings.maxProjectionBytes, settings.maxEntities]) {
        if (!Number.isSafeInteger(value) || value < 1) {
            throw agentError('INVALID_ARGUMENT', 'AG-UI limits must be positive safe integers');
        }
    }
    if (undefined !== settings.onListenerError && typeof settings.onListenerError !== 'function') {
        throw agentError('INVALID_ARGUMENT', 'onListenerError must be a function');
    }
    let previous: InvocationCall | undefined;
    const attach = (call: InvocationCall, listener: AgUiListener): InvocationCall => {
        previous = call;
        const projection = new AgUiProjection(call, listener, settings);
        let unsubscribe = (): void => undefined;
        projection.start();
        unsubscribe = call.events(event => {
            projection.accept(event);
            if (projection.isFinished()) { unsubscribe(); }
        });
        if (projection.isFinished()) { unsubscribe(); }
        // client.close 会清掉事件监听，这时只能靠 completion 收尾。
        void call.completion().then(snapshot => {
            projection.finish(snapshot);
            unsubscribe();
        }, error => {
            projection.fail(error);
            unsubscribe();
        });
        return call;
    };
    return Object.freeze({
        invoke(request, listener) {
            checkListener(listener);
            if (!isObject(request) || (undefined !== request.mode && request.mode !== 'STREAMING')) {
                throw agentError('INVALID_ARGUMENT', 'AG-UI only supports STREAMING');
            }
            return attach(client.invoke({ ...request, mode: 'STREAMING' }), listener);
        },
        continueInput(request, listener) {
            checkListener(listener);
            if (!isObject(request) || request.relatedInvocationRef !== previous?.invocationRef) {
                throw agentError('INVALID_CONTINUATION', 'continue the latest invocation created by this adapter');
            }
            return attach(client.continueInput(request), listener);
        },
    } satisfies AgUiAdapter);
}

function checkListener(listener: AgUiListener): void {
    if (typeof listener !== 'function') {
        throw agentError('INVALID_ARGUMENT', 'AG-UI listener must be a function');
    }
}
