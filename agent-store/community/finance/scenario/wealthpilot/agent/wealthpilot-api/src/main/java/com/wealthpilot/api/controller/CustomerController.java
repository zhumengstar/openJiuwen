/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.wealthpilot.mcp.McpClient;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户透传 API（重写为同步阻塞风格，逐端点对齐 Python backend/app/api/customers.py）：
 * GET /api/customers、GET /api/customers/{id}/summary。
 *
 * <p>.block() 于 Tomcat 线程可接受——MCP 调用有 30s 超时（McpToolCaller CALL_TIMEOUT），
 * 消除旧版 Mono 内 block 混用（实施计划 P2 修订项）。响应一律 LinkedHashMap 透传，
 * 键名保持服务端原样（命名策略不改 Map key）；例外：summary 顶层键与 stats 内四键
 * 为 Python 同款 camelCase 字面量（heldCount/recommendedCount/maturedCount/holdingValue，
 * 前端 types.ts CustomerSummary 契约）。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api/customers")
@RequiredArgsConstructor
public class CustomerController {
    private final McpClient mcpClient;

    /**
     * Python customers.py list_customers：直接透传 client.list_customers 结果 Map
     * （{customers:[...], total:...}）；search 可空（null/空串时 client 侧省略该入参键）。
     */
    @GetMapping
    public Map<String, Object> listCustomers(
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "50") Integer pageSize) {
        return mcpClient.listCustomers(search, page, pageSize).block();
    }

    /**
     * Python customer_summary：右侧 360 侧栏数据（基础信息 + 持仓/推荐/到期计数摘要）。
     * getCustomerFull empty（MCP ok=false）→ 404 {"detail":"客户不存在"}（Phase 1 契约：
     * Mono.empty=404 语义；替换旧版 RuntimeException→500 的缺陷）。
     */
    @GetMapping("/{customerId}/summary")
    public Map<String, Object> customerSummary(@PathVariable Integer customerId) {
        Map<String, Object> full = mcpClient.getCustomerFull(customerId).block();
        if (full == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "客户不存在");
        }
        Map<String, Object> customer = asMap(full.get("customer"));
        List<?> held = asList(full.get("heldProducts"));

        // Python: MCP customer_detail 字段为 recommendations（含 score/priority）；兼容 REST 形态
        // recommended = full.get("recommendations") or full.get("recommendedProducts") or []
        List<?> recommended = asList(full.get("recommendations"));
        if (recommended.isEmpty()) {
            recommended = asList(full.get("recommendedProducts"));
        }
        List<?> matured = asList(full.get("maturedProducts"));

        // stats 必须与返回的明细列表同源（Python 注释：前端环形图以 holdingValue 为分母）
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("heldCount", held.size());
        stats.put("recommendedCount", recommended.size());
        stats.put("maturedCount", matured.size());

        // Python: round(sum(float(p.BAL or p.current_value or p.purchase_amount or 0)), 2)
        // 余额字段三级回落，`or` 为 Python falsy 语义（0/""/None 均回落下一键）
        stats.put("holdingValue", holdingValue(held));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("customer", customer);
        body.put("assetInfo", asMap(full.get("assetInfo")));
        body.put("activityInfo", asMap(full.get("activityInfo")));
        body.put("stats", stats);
        body.put("heldProducts", held);
        body.put("recommendedProducts", recommended);
        body.put("maturedProducts", matured);
        return body;
    }

    /**
     * Python sum(float(p.get("BAL") or p.get("current_value") or p.get("purchase_amount") or 0)) 后 round 2 位
     */
    static double holdingValue(List<?> held) {
        double total = 0.0;
        for (Object item : held) {
            if (item instanceof Map<?, ?> product) {
                // Arrays.asList 而非 List.of：允许元素为 null（键缺失时旧 varargs 可空，语义不变）
        total += toDouble(firstTruthy(Arrays.asList(product.get("BAL"), product.get("current_value"),
                product.get("purchase_amount"))));
            }
        }

        // Python round(x, 2) 为银行家舍入（half-even）；BigDecimal.valueOf 走 Double.toString
        // 十进制表示，与 Python repr 舍入语义一致
        return BigDecimal.valueOf(total).setScale(2, RoundingMode.HALF_EVEN).doubleValue();
    }

    /**
     * Python `a or b or c or 0` 的 falsy 链：返回首个 truthy 值，全 falsy → 0
     */
    static Object firstTruthy(List<Object> values) {
        for (Object value : values) {
            if (truthy(value)) {
                return value;
            }
        }
        return 0;
    }

    /**
     * Python truthiness：None/False/0/0.0/""/空容器 为 falsy，其余 truthy
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /**
     * float(v)：数字直取；字符串解析（Python float("abc") 抛 ValueError→500，此处宽容按 0 处理）
     */
    static double toDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.strip());
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }
        return 0.0;
    }

    /**
     * Python `full.get(k) or {}`：非 Map（含 null）→ 空 LinkedHashMap（透传值原样引用，不复制）
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : new LinkedHashMap<>();
    }

    /**
     * Python `full.get(k) or []`：非 List（含 null）→ 空列表
     */
    static List<?> asList(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }
}
