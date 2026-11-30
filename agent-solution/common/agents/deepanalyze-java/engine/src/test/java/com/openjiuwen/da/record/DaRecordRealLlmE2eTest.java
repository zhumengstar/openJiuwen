/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 记录面真模型 E2E：真 LLM 任务完成后，执行记录写入共享 PG，agent
 * 账号可直读 workflows 终态、a2a_task_id 以及 workflow_logs 事件序列。
 * tenant 记账由其他测试覆盖；workflows 表无 tenant 列，不在本测试断言。
 *
 * <p>Env（缺任一类级 DISABLED——先于 Spring 上下文构建，skipped 计数
 * 在 surefire 输出可见——静默空批防线）：
 * OPENJIUWEN_API_KEY／OPENJIUWEN_BASE_URL／OPENJIUWEN_MODEL（真模型，
 * volcano 网关 flash 矩阵：max_tokens 建议 ≥2000——三模型全推理模型）＋
 * DA_PG_JDBC_URL／DA_PG_USER／DA_PG_PASSWORD（agent 账号读写数据面，
 * 启动期执行 agent-schema.sql 幂等演进）。</p>
 *
 * @since 0.1.4
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=${OPENJIUWEN_API_KEY:}",
                "deepanalyze.model.backend.base_url=${OPENJIUWEN_BASE_URL:}",
                "deepanalyze.model.model.model=${OPENJIUWEN_MODEL:glm-5.3-flash}",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.data.pg.enabled=true",
                "deepanalyze.data.pg.jdbc-url=${DA_PG_JDBC_URL:}",
                "deepanalyze.data.pg.username=${DA_PG_USER:}",
                "deepanalyze.data.pg.password=${DA_PG_PASSWORD:}"})
@org.junit.jupiter.api.condition.EnabledIf("com.openjiuwen.da.record.DaRecordRealLlmE2eTest#envReady")
public class DaRecordRealLlmE2eTest {
    private static final String API_KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE_URL = System.getenv("OPENJIUWEN_BASE_URL");
    private static final String MODEL = System.getenv("OPENJIUWEN_MODEL");
    private static final String PG_URL = System.getenv("DA_PG_JDBC_URL");
    private static final String PG_USER = System.getenv("DA_PG_USER");
    private static final String PG_PASSWORD = System.getenv("DA_PG_PASSWORD");

    @LocalServerPort
    private int port;

    /**
     * 类级门控（@EnabledIf——先于 Spring 上下文构建，缺 env 时 pg.enabled
     * ＋空 jdbc-url 的装配期 fail-fast 不会触发；disabled 计入 surefire
     * skipped，静默空批防线可见）。
     *
     * @return 六环境变量齐备为 true
     */
    static boolean envReady() {
        return API_KEY != null && BASE_URL != null && MODEL != null
                && PG_URL != null && PG_USER != null && PG_PASSWORD != null;
    }

    /**
     * 真模型直答任务：/run 同步完成 → workflows 行终态 completed＋
     * a2a_task_id 落键（compat taskId 双列承载）、workflow_logs 含
     * answer 事件。tenant 记账由其他测试覆盖，本测试不断言 workflows
     * 表的 tenant 字段。
     *
     * @throws Exception 模型调用或断言失败
     */
    @Test
    void realLlmTask_landsRecordedWorkflowAndLogs() throws Exception {
        String sessionId = "e2e-real-" + System.currentTimeMillis();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run"))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "application/json")
                .header("X-Da-Tenant-Id", "e2e-tenant")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"" + sessionId + "\","
                                + "\"input\":\"用一句话回答：1+1 等于几？\"}"))
                .build();
        HttpResponse<String> response = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build()
                .send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);

        // 记录面经异步 writer——轮询落库（终态行出现即断言面齐）
        JdbcTemplate pg = pg();
        long deadline = System.currentTimeMillis() + 30_000L;
        List<Map<String, Object>> workflows = List.of();
        while (System.currentTimeMillis() < deadline) {
            workflows = pg.queryForList(
                    "SELECT status, a2a_task_id FROM workflows WHERE session_id = ?", sessionId);
            if (!workflows.isEmpty() && !"running".equals(workflows.get(0).get("status"))) {
                break;
            }
            Thread.sleep(500L);
        }
        assertThat(workflows).as("workflows 行应已落终态").hasSize(1);
        assertThat(workflows.get(0).get("status")).isEqualTo("completed");
        assertThat(workflows.get(0).get("a2a_task_id"))
                .as("compat taskId 应经 metadata 落 a2a_task_id 双列").isNotNull();
        List<String> eventTypes = pg.queryForList(
                "SELECT event_type FROM workflow_logs wl JOIN workflows w "
                        + "ON wl.workflow_id = w.id WHERE w.session_id = ? "
                        + "ORDER BY wl.turn", String.class, sessionId);
        assertThat(eventTypes).contains("answer");
        // 清理（e2e 会话数据不留库——模型行为可能触发 memory/report，一并清）
        pg.update("DELETE FROM workflow_logs WHERE workflow_id IN "
                + "(SELECT id FROM workflows WHERE session_id = ?)", sessionId);
        pg.update("DELETE FROM reports WHERE session_id = ?", sessionId);
        pg.update("DELETE FROM session_memory WHERE session_id = ?", sessionId);
        pg.update("DELETE FROM workflows WHERE session_id = ?", sessionId);
    }

    private JdbcTemplate pg() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(PG_URL);
        dataSource.setUsername(PG_USER);
        dataSource.setPassword(PG_PASSWORD);
        return new JdbcTemplate(dataSource);
    }
}
