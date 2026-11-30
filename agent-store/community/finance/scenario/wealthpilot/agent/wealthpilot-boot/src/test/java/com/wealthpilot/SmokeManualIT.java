/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.wealthpilot.ManualItSupport.aggregateText;
import static com.wealthpilot.ManualItSupport.asMap;
import static com.wealthpilot.ManualItSupport.assumeBackendReady;
import static com.wealthpilot.ManualItSupport.chat;
import static com.wealthpilot.ManualItSupport.get;
import static com.wealthpilot.ManualItSupport.getNoAuth;
import static com.wealthpilot.ManualItSupport.impression;
import static com.wealthpilot.ManualItSupport.maskedToken;
import static com.wealthpilot.ManualItSupport.post;
import static com.wealthpilot.ManualItSupport.asList;
import static com.wealthpilot.ManualItSupport.BASE_URL;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实网关 + 真实 MCP 的端到端冒烟手工测试。默认 {@link Disabled}，不参与常规 {@code mvn test}。
 *
 * <p>顺序流程（{@link MethodOrderer.OrderAnnotation}）：</p>
 * <ol>
 * <li>health → 200 {status:ok}；</li>
 * <li>无 token 访问 /api/customers → 401 {detail:未授权}（FastAPI 风格）；</li>
 * <li>customers 列表 → 200，取首个客户做后续样例；</li>
 * <li>summary → 200，含 customer + stats；</li>
 * <li>建会话 → 201；</li>
 * <li>chat 一轮 → 帧类型集合含 text + done、无 error，assistant 落库；</li>
 * <li>memory 端点 → 200 裸数组；</li>
 * <li>admin models GET + ping（token 打码、真实网关 ok=true）；</li>
 * <li>admin mcp GET + test（真实 MCP ok=true、列出工具）；</li>
 * <li>admin skills GET；</li>
 * <li>first-impression stream 两次（流式 → 回放），两轮均收尾(done)、无 error 帧且有非空文本。</li>
 * </ol>
 *
 * <p>前置：后端已用真实网关（WEALTHPILOT_LLM_*）+ 真实 MCP（3101/3102）启动。本测试自身仅需
 * WEALTHPILOT_API_TOKEN（对后端 Bearer 鉴权）+ 可选 WEALTHPILOT_IT_BASE_URL；网关/MCP 凭证是
 * **后端进程**的环境，不由本测试读取。凭证一律来自环境变量，代码不含任何 token 明文。</p>
 *
 * <p>启用（Git Bash）：</p>
 * <pre>
 * export JAVA_HOME=/c/tools/jdk-17.0.20.1+1
 * export PATH="$JAVA_HOME/bin:/c/tools/apache-maven-3.9.6/bin:$PATH"
 * set -a &amp;&amp; source /c/code/WealthPilot-java/.env &amp;&amp; set +a
 * export WEALTHPILOT_IT_BASE_URL=http://127.0.0.1:8000
 * mvn -q -pl wealthpilot-boot -am test -Dtest=SmokeManualIT \
 * -Dsurefire.failIfNoSpecifiedTests=false \
 * "-Djunit.jupiter.conditions.deactivate=org.junit.*DisabledCondition"
 * </pre>
 */
@Disabled("手工冒烟测试：需运行中的后端 + 真实网关/MCP + WEALTHPILOT_API_TOKEN，启用见类 javadoc")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SmokeManualIT {
    private static final Logger log = LoggerFactory.getLogger(SmokeManualIT.class);

    static int customerId;
    static String sessionId;

    @BeforeAll
    static void ready() {
        assumeBackendReady();
        log.info("[SMOKE] base={} token={}", BASE_URL, maskedToken());
    }

    @Test
    @Order(1)
    void health() throws Exception {
        ManualItSupport.HttpResult r = get("/api/health");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("ok");
    }

    @Test
    @Order(2)
    void noTokenIsUnauthorized() throws Exception {
        ManualItSupport.HttpResult r = getNoAuth("/api/customers");
        assertThat(r.status()).as("无 token 应 401").isEqualTo(401);
        assertThat(r.body()).as("401 体固定 FastAPI 风格 {detail:未授权}").contains("未授权");
    }

    @Test
    @Order(3)
    void customersList() throws Exception {
        ManualItSupport.HttpResult r = get("/api/customers");
        assertThat(r.status()).isEqualTo(200);
        Map<String, Object> m = asMap(r.body());
        assertThat(m).containsKey("customers");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> customers = (List<Map<String, Object>>) m.get("customers");
        assertThat(customers).as("客户列表应非空（真实 MCP 数据源）").isNotEmpty();
        Object id = customers.get(0).get("id");
        Assumptions.assumeTrue(id != null, "客户行无 id，跳过后续");
        customerId = Integer.parseInt(String.valueOf(id));
        log.info("[SMOKE] 选定客户 id={}", customerId);
    }

    @Test
    @Order(4)
    void customerSummary() throws Exception {
        ManualItSupport.HttpResult r = get("/api/customers/" + customerId + "/summary");
        assertThat(r.status()).isEqualTo(200);
        Map<String, Object> m = asMap(r.body());
        assertThat(m).containsKeys("customer", "stats");
    }

    @Test
    @Order(5)
    void createSession() throws Exception {
        ManualItSupport.HttpResult r = post("/api/customers/" + customerId + "/sessions", Map.of("title", "smoke"));
        assertThat(r.status()).isEqualTo(201);
        sessionId = String.valueOf(asMap(r.body()).get("id"));
        assertThat(sessionId).isNotBlank();
    }

    @Test
    @Order(6)
    void chatOneRound() throws Exception {
        List<Map<String, Object>> frames = chat(sessionId, "你好，请简单介绍下我的持仓情况");
        Set<Object> types = frameTypes(frames);
        log.info("[SMOKE] chat 帧类型={} 帧数={}", types, frames.size());
        assertThat(types).as("帧类型集合应含 text 与 done").contains("text", "done");
        assertThat(types).as("不应有 error 帧").doesNotContain("error");

        // assistant 落库
        ManualItSupport.HttpResult m = get("/api/sessions/" + sessionId + "/messages");
        assertThat(m.status()).isEqualTo(200);
        List<Map<String, Object>> msgs = asList(m.body());
        assertThat(msgs).anyMatch(x -> "user".equals(x.get("role")));
        assertThat(msgs).anyMatch(x -> "assistant".equals(x.get("role")));
    }

    @Test
    @Order(7)
    void memoryEndpoint() throws Exception {
        ManualItSupport.HttpResult r = get("/api/customers/" + customerId + "/memory");
        assertThat(r.status()).isEqualTo(200);

        // 裸数组（可反序列化为 List 即通过）
        asList(r.body());
    }

    @Test
    @Order(8)
    void adminModelsListAndPing() throws Exception {
        ManualItSupport.HttpResult r = get("/api/admin/model");
        assertThat(r.status()).isEqualTo(200);
        Map<String, Object> m = asMap(r.body());
        assertThat(m).containsKey("models");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) m.get("models");
        assertThat(models).as("模型行应非空").isNotEmpty();

        // token 永不明文：每行 token 为空或全打码星号
        for (Map<String, Object> row : models) {
            String tok = String.valueOf(row.getOrDefault("token", ""));
            assertThat(tok.isEmpty() || tok.chars().allMatch(c -> c == '*'))
                    .as("admin 模型 token 必须打码（空或星号），行 id=" + row.get("id")).isTrue();
        }

        // 真实网关 ping 首个模型行
        int modelRowId = Integer.parseInt(String.valueOf(models.get(0).get("id")));
        ManualItSupport.HttpResult ping = post("/api/admin/model/" + modelRowId + "/test", null);
        assertThat(ping.status()).isEqualTo(200);
        Map<String, Object> pr = asMap(ping.body());
        log.info("[SMOKE] model ping ok={} latency_ms={}", pr.get("ok"), pr.get("latency_ms"));
        assertThat(pr).containsKey("ok");
        assertThat(pr.get("ok")).as("真实网关 ping 应成功").isEqualTo(true);
    }

    @Test
    @Order(9)
    void adminMcpListAndTest() throws Exception {
        ManualItSupport.HttpResult r = get("/api/admin/mcp");
        assertThat(r.status()).isEqualTo(200);
        Map<String, Object> m = asMap(r.body());
        assertThat(m).containsKey("servers");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> servers = (List<Map<String, Object>>) m.get("servers");
        assertThat(servers).as("MCP 行应非空").isNotEmpty();

        int mcpRowId = Integer.parseInt(String.valueOf(servers.get(0).get("id")));
        ManualItSupport.HttpResult test = post("/api/admin/mcp/" + mcpRowId + "/test", null);
        assertThat(test.status()).isEqualTo(200);
        Map<String, Object> tr = asMap(test.body());
        log.info("[SMOKE] mcp test ok={} tools={}", tr.get("ok"), tr.get("tools"));
        assertThat(tr.get("ok")).as("真实 MCP 连通测试应成功").isEqualTo(true);
    }

    @Test
    @Order(10)
    void adminSkillsList() throws Exception {
        ManualItSupport.HttpResult r = get("/api/admin/skills");
        assertThat(r.status()).isEqualTo(200);
        Map<String, Object> m = asMap(r.body());
        assertThat(m).containsKey("skills");
    }

    @Test
    @Order(11)
    void firstImpressionStreamTwice() throws Exception {
        List<Map<String, Object>> first = impression(customerId);
        Set<Object> t1 = frameTypes(first);
        log.info("[SMOKE] 初印象第 1 次(流式)帧类型={} 帧数={}", t1, first.size());
        assertThat(t1).as("第 1 次(流式)应含 done").contains("done");
        assertThat(t1).as("第 1 次(流式)不应有 error 帧").doesNotContain("error");

        List<Map<String, Object>> second = impression(customerId);
        Set<Object> t2 = frameTypes(second);
        log.info("[SMOKE] 初印象第 2 次(回放)帧类型={} 帧数={}", t2, second.size());
        assertThat(t2).as("第 2 次(回放)应含 done").contains("done");
        assertThat(t2).as("第 2 次(回放)不应有 error 帧").doesNotContain("error");

        // 两次都应产出非空人类可读文本（回放命中缓存，文本一致或等价）
        assertThat(aggregateText(first)).as("第 1 次初印象应有文本").isNotBlank();
        assertThat(aggregateText(second)).as("第 2 次初印象(回放)应有文本").isNotBlank();
    }

    static Set<Object> frameTypes(List<Map<String, Object>> frames) {
        Set<Object> s = new HashSet<>();
        for (Map<String, Object> f : frames) {
            s.add(f.get("type"));
        }
        return s;
    }
}
