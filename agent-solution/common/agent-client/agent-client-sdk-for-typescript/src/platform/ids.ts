/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

interface CryptoLike {
    randomUUID?: () => string;
    getRandomValues?: (array: Uint8Array) => Uint8Array;
}

function cryptoApi(): CryptoLike | undefined {
    const candidate = (globalThis as { crypto?: CryptoLike }).crypto;
    return typeof candidate === 'object' && null !== candidate ? candidate : undefined;
}

function fillRandom(bytes: Uint8Array): void {
    const api = cryptoApi();
    if (undefined !== api && typeof api.getRandomValues === 'function') {
        api.getRandomValues(bytes);
        return;
    }
    // Node 18 没有全局 crypto，且 SDK 不引用 Node 内建模块；这些标识只要求唯一，不用于安全用途。
    for (let i = 0; i < bytes.length; i++) {
        bytes[i] = Math.floor(Math.random() * 256);
    }
}

/**
 * 生成 uuid v4。
 *
 * @returns uuid 字符串
 */
export function uuid(): string {
    const api = cryptoApi();
    if (undefined !== api && typeof api.randomUUID === 'function') {
        return api.randomUUID();
    }
    const bytes = new Uint8Array(16);
    fillRandom(bytes);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}
