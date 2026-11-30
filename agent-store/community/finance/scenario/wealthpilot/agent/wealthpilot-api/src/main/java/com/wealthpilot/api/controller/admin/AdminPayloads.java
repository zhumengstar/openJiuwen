/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller.admin;

import java.util.Map;
import java.util.OptionalInt;

/**
 * 管理页请求体（Map&lt;String,Object&gt; 形态，模拟 FastAPI pydantic 的宽松强制转换）取值助手。
 *
 * <p>Python 基线里 POST 创建体由 pydantic ModelIn/McpServerIn 做类型强制（lax 模式：
 * 数字字符串可转 int），类型不合法 → 422；本项目契约统一 400，故这里抛
 * {@link IllegalArgumentException}（消息与 domain store 的 patch 助手同款
 * "字段类型不合法：{key}"），由控制器捕获转 ResponseStatusException(400)。</p>
 */
final class AdminPayloads {
    private AdminPayloads() {
    }

    /**
     * Python str(payload.get(k) or "")：null/缺键 → ""（非字符串按 String.valueOf 强转）
     */
    static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * pydantic bool 字段：Boolean 原样；null/缺键 → 默认值；其它类型 → IAE（422→400 语义）
     */
    static boolean boolOr(Object value, boolean fallback, String key) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException("字段类型不合法：" + key);
    }

    /**
     * pydantic int 字段（lax：数字与纯数字字符串均可）；null/缺键 → 默认值；其它 → IAE
     */
    static int intOr(Object value, int fallback, String key) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // fall through 统一抛类型不合法
            }
        }
        throw new IllegalArgumentException("字段类型不合法：" + key);
    }

    /**
     * Integer 可空字段（草稿测试适配：int | None）；null/缺键 → OptionalInt.empty()；数字字符串可转
     */
    static OptionalInt intOrNull(Object value, String key) {
        if (value == null) {
            return OptionalInt.empty();
        }
        if (value instanceof Number n) {
            return OptionalInt.of(n.intValue());
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return OptionalInt.of(Integer.parseInt(s.trim()));
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        throw new IllegalArgumentException("字段类型不合法：" + key);
    }

    /**
     * 对 patch 里的字符串键做 strip（Python admin_model.py/admin_mcp.py update_*：
     * payload.name.strip() if payload.name is not None else None——仅 name/base_url/model/url，
     * token/api_token 不 strip）。键缺省或值非 String 时不动。
     */
    static void stripStringKeys(Map<String, Object> patch, String... keys) {
        for (String key : keys) {
            if (patch.get(key) instanceof String s) {
                patch.put(key, s.strip());
            }
        }
    }
}
