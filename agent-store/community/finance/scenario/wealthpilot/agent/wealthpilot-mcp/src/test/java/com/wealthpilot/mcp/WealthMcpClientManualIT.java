/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp;

import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.mcp.transport.McpToolCaller;
import com.wealthpilot.mcp.transport.McpToolInfo;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对真实 wealth-mcp 服务端（:3101 客户 / :3102 产品）的冒烟 IT。
 * 默认 @Disabled（CI 无 MCP server）；冒烟时打开：需先启动 backend 的 MCP 服务。
 * 运行方式：mvn -pl wealthpilot-mcp -am test -Dtest=WealthMcpClientManualIT
 * -Dsurefire.failIfNoSpecifiedTests=false
 * -Djunit.jupiter.conditions.deactivate=org.junit.*DisabledCondition
 * （注意：@Disabled 的处理器是 engine 包的 org.junit.jupiter.engine.extension.DisabledCondition，
 * 写 api.condition 包 FQCN 不生效，测试会静默 skip；必须用通配符形式）
 *
 * <p>验收（对齐计划 Phase 1）：list/detail/product 三通；不存在客户 detail → empty。</p>
 */
@Disabled("需要真实 MCP server（localhost:3101/3102），仅冒烟时手动打开")
class WealthMcpClientManualIT {
    private static final Logger log = LoggerFactory.getLogger(WealthMcpClientManualIT.class);

    private WealthMcpClient newClient() {
        return new WealthMcpClient(new McpToolCaller(), new WealthpilotProperties());
    }

    @Test
    void smoke_listDetailProduct_and404() {
        McpToolCaller caller = new McpToolCaller();
        WealthpilotProperties props = new WealthpilotProperties();
        WealthMcpClient client = new WealthMcpClient(caller, props);

        // 1) 客户列表
        Map<String, Object> list = client.listCustomers(null, 1, 50).block(Duration.ofSeconds(40));
        log.info("[IT] listCustomers keys={}", list == null ? null : list.keySet());
        assertThat(list).isNotNull().containsKey("customers");
        List<?> customers = (List<?>) list.get("customers");
        assertThat(customers).isNotEmpty();

        // 取第一个客户 id 做 detail
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) customers.get(0);
        Object idVal = first.get("id") != null ? first.get("id") : first.get("customerId");
        int customerId = Integer.parseInt(String.valueOf(idVal));

        // 2) 客户详情
        Map<String, Object> detail = client.getCustomerFull(customerId).block(Duration.ofSeconds(40));
        log.info("[IT] getCustomerFull({}) keys={}", customerId, detail == null ? null : detail.keySet());
        assertThat(detail).isNotNull().containsKey("customer");

        // 3) 产品检索
        Map<String, Object> products = client.listProducts(null, null, null, 1, 50).block(Duration.ofSeconds(40));
        log.info("[IT] listProducts keys={}", products == null ? null : products.keySet());
        assertThat(products).isNotNull().containsKey("products");

        // 4) 不存在客户 → empty（404 语义）
        assertThat(client.getCustomerFull(99999999L).blockOptional(Duration.ofSeconds(40))).isEmpty();

        // 5) listTools 通路（Phase 5 admin test 复用）
        List<McpToolInfo> tools = caller.listTools(props.getMcp().getCustomerUrl()).block(Duration.ofSeconds(40));
        log.info("[IT] listTools={}", tools);
        assertThat(tools).isNotEmpty();
    }
}
