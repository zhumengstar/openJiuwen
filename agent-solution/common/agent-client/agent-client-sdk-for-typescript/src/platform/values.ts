/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/** 普通 JSON 对象。 */
export type JsonObject = Record<string, unknown>;

const encoder = new TextEncoder();

/**
 * 是否为非 null、非数组的对象。
 *
 * @param value 任意值
 * @returns 是对象返回 true
 */
export function isObject(value: unknown): value is JsonObject {
    return typeof value === 'object' && null !== value && !Array.isArray(value);
}

/**
 * 是否为自有属性。
 *
 * @param value 对象
 * @param key 键
 * @returns 自有属性返回 true
 */
export function hasOwn(value: object, key: string): boolean {
    return Object.prototype.hasOwnProperty.call(value, key);
}

/**
 * 读取对象字段；路径中任一层不是对象时返回 undefined。
 *
 * @param value 起点
 * @param keys 字段路径
 * @returns 字段值
 */
export function path(value: unknown, ...keys: string[]): unknown {
    let current: unknown = value;
    for (const key of keys) {
        if (!isObject(current)) {
            return undefined;
        }
        current = current[key];
    }
    return current;
}

/**
 * 读取字符串字段；非字符串返回 undefined。
 *
 * @param value 起点
 * @param keys 字段路径
 * @returns 字符串或 undefined
 */
export function str(value: unknown, ...keys: string[]): string | undefined {
    const found = path(value, ...keys);
    return typeof found === 'string' ? found : undefined;
}

/**
 * 读取非空字符串字段。
 *
 * @param value 起点
 * @param keys 字段路径
 * @returns 非空字符串或 undefined
 */
export function nonBlank(value: unknown, ...keys: string[]): string | undefined {
    const found = str(value, ...keys);
    return undefined !== found && '' !== found.trim() ? found : undefined;
}

/**
 * 按 Jackson asText 语义把标量转为文本；对象和数组返回 undefined。
 *
 * @param value 任意值
 * @returns 文本或 undefined
 */
export function scalarText(value: unknown): string | undefined {
    if (typeof value === 'string') {
        return value;
    } else if (typeof value === 'number' || typeof value === 'boolean') {
        return String(value);
    } else {
        return undefined;
    }
}

/**
 * UTF-8 字节数。
 *
 * @param text 文本
 * @returns 字节数
 */
export function utf8Bytes(text: string): number {
    return encoder.encode(text).length;
}

/**
 * 按 UTF-8 字节数截断，不截断多字节字符。
 *
 * @param text 文本
 * @param maxBytes 字节上限
 * @returns 截断后的文本
 */
export function truncateUtf8(text: string, maxBytes: number): string {
    if (maxBytes <= 0) {
        return '';
    }
    const bytes = encoder.encode(text);
    if (bytes.length <= maxBytes) {
        return text;
    }
    let end = maxBytes;
    while (end > 0 && 0x80 === (bytes[end] & 0xc0)) {
        end--;
    }
    return new TextDecoder().decode(bytes.subarray(0, end));
}

/**
 * 按字符数截断。
 *
 * @param text 文本
 * @param maxChars 字符上限
 * @returns 截断后的文本
 */
export function truncateChars(text: string, maxChars: number): string {
    return text.length <= maxChars ? text : text.slice(0, maxChars);
}

/**
 * 深拷贝并冻结 JSON 值；无法 JSON 化的值原样返回。
 *
 * @param value 任意值
 * @returns 冻结副本
 */
export function frozenCopy<T>(value: T): T {
    if (typeof value !== 'object' || null === value) {
        return value;
    }
    if (Array.isArray(value)) {
        return Object.freeze(value.map((item) => frozenCopy(item))) as unknown as T;
    }
    const out: JsonObject = {};
    for (const [key, nested] of Object.entries(value as JsonObject)) {
        Object.defineProperty(out, key, { value: frozenCopy(nested), enumerable: true });
    }
    return Object.freeze(out) as T;
}

/**
 * 估算任意值序列化后的字节数（同 Java CallTreeReducer.estimateBytes）。
 *
 * @param value 任意值
 * @returns 估算字节数
 */
export function estimateBytes(value: unknown): number {
    if (null === value || undefined === value) {
        return 4;
    }
    if (typeof value === 'string') {
        return utf8Bytes(value);
    }
    if (Array.isArray(value)) {
        let size = 2;
        for (const item of value) {
            size += estimateBytes(item);
        }
        return size;
    }
    if (isObject(value)) {
        let size = 2;
        for (const [key, nested] of Object.entries(value)) {
            size += utf8Bytes(key) + estimateBytes(nested);
        }
        return size;
    }
    return utf8Bytes(String(value));
}

/**
 * 把任意抛出值转为消息文本，截断到 1 KiB。
 *
 * @param thrown 抛出值
 * @returns 消息文本
 */
export function thrownMessage(thrown: unknown): string {
    let message: string;
    try {
        const candidate = isObject(thrown) || thrown instanceof Error
            ? (thrown as { message?: unknown }).message : undefined;
        message = String(candidate ?? thrown);
    } catch {
        message = 'unprintable error';
    }
    return truncateUtf8(message, 1024);
}

/** 仅赋值已定义的字段，保持可选属性缺省时不存在。 */
export function assignDefined<T extends object, K extends keyof T>(target: T, key: K, value: T[K] | undefined): void {
    if (undefined !== value) {
        target[key] = value;
    }
}
