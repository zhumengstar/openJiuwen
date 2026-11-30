/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/** 等待异步结果或中止；原 Promise 的迟到结果只做清理，不改变已结算的结果。 */
export function untilAborted<T>(promise: Promise<T>, signal: AbortSignal, reason: () => unknown): Promise<T> {
    if (signal.aborted) {
        void promise.catch(() => undefined);
        return Promise.reject(reason());
    }
    return new Promise<T>((resolve, reject) => {
        const onAbort = (): void => reject(reason());
        signal.addEventListener('abort', onAbort, { once: true });
        promise.then((value) => {
            signal.removeEventListener('abort', onAbort);
            resolve(value);
        }, (error: unknown) => {
            signal.removeEventListener('abort', onAbort);
            reject(error);
        });
    });
}
