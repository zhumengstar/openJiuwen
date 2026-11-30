/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/** 内部可结算的 Promise。缓存的等待入口未被消费时也不会产生未处理拒绝。 */
export class Deferred<T> {
    readonly promise: Promise<T>;
    resolve: (value: T) => void = () => undefined;
    reject: (reason: unknown) => void = () => undefined;

    constructor() {
        this.promise = new Promise<T>((resolve, reject) => {
            this.resolve = resolve;
            this.reject = reject;
        });
        // 调用方仍会收到拒绝；这里只避免没人等待时变成未处理拒绝。
        void this.promise.catch(() => undefined);
    }
}
