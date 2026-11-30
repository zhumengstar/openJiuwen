/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/** 毫秒值上限（setTimeout 上限）。 */
export const MAX_TIMER_MS = 2 ** 31 - 1;

/** 计时器句柄。 */
export type TimerHandle = { readonly id: unknown };

/** 时钟与计时器；调用时才读取全局函数，便于测试替换。 */
export interface Clock {
    now(): number;
    after(delayMs: number, task: () => void): TimerHandle;
    clear(handle: TimerHandle | undefined): void;
}

/** 基于全局 setTimeout 的时钟。 */
export const systemClock: Clock = {
    now(): number {
        return Date.now();
    },
    after(delayMs: number, task: () => void): TimerHandle {
        return { id: globalThis.setTimeout(task, Math.max(0, delayMs)) };
    },
    clear(handle: TimerHandle | undefined): void {
        if (undefined !== handle) {
            globalThis.clearTimeout(handle.id as ReturnType<typeof setTimeout>);
        }
    },
};
