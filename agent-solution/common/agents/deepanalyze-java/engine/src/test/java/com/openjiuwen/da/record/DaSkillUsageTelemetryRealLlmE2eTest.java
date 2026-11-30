/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * 技能遥测落库的真 LLM E2E：真模型任务内调用 skill_invoke，真实 chunk 流
 * 经 DaSkillUsageRecorder 命中可丢弃通道 upsert，共享 PG 的 skill_usage 行
 * use_count 递增。遥测由 tool_call chunk 触发，与 invoke 成败无关；技能物化
 * 按 skills-sync-interval-ms 节拍执行，缺省 300s 远于测试窗口，因此技能不会
 * 物化，invoke 恒返回 not found，而遥测仍应命中。
 *
 * <p>自建 JDBC 数据源插入 agent_skills manual 生效行（upsertOnHubInstall 同列形），
 * 测试行 finally 清理；技能目录指向类加载期建的专属临时目录——即使物化真的发生
 * （同步节拍被调小等形态），残留也只落临时目录，不污染工作树。</p>
 *
 * <p>Env（类级 @EnabledIf，先于 Spring 上下文；列形同 DaRecordRealLlmE2eTest）：
 * OPENJIUWEN_API_KEY／OPENJIUWEN_BASE_URL／OPENJIUWEN_MODEL ＋
 * DA_PG_JDBC_URL／DA_PG_USER／DA_PG_PASSWORD（须已具备记录面基线 schema，
 * agent-schema.sql 只演进不建基线表）。</p>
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
                "deepanalyze.compat.require-session-binding=false",
                "deepanalyze.skills.local-fallback-dir=${da.e2e.usage.skills.dir}",
                "deepanalyze.data.pg.enabled=true",
                "deepanalyze.data.pg.jdbc-url=${DA_PG_JDBC_URL:}",
                "deepanalyze.data.pg.username=${DA_PG_USER:}",
                "deepanalyze.data.pg.password=${DA_PG_PASSWORD:}"})
@org.junit.jupiter.api.condition.EnabledIf(
        "com.openjiuwen.da.record.DaSkillUsageTelemetryRealLlmE2eTest#envReady")
class DaSkillUsageTelemetryRealLlmE2eTest {
    private static final String API_KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE_URL = System.getenv("OPENJIUWEN_BASE_URL");
    private static final String MODEL = System.getenv("OPENJIUWEN_MODEL");
    private static final String PG_URL = System.getenv("DA_PG_JDBC_URL");
    private static final String PG_USER = System.getenv("DA_PG_USER");
    private static final String PG_PASSWORD = System.getenv("DA_PG_PASSWORD");
    private static final String SKILL_NAME = "skl-e2e-usage";

    static {
        // 类加载期建空临时目录写系统属性（Spring 占位符消费）——物化残留的兜底落点
        try {
            Path dir = Files.createTempDirectory("da-skill-usage-e2e");
            System.setProperty("da.e2e.usage.skills.dir", dir.toString());
        } catch (IOException ex) {
            throw new IllegalStateException("prepare skills dir failed", ex);
        }
    }

    @LocalServerPort
    private int port;

    /**
     * 类级门控（先于 Spring 上下文构建——缺 PG env 时 pg.enabled＋空 jdbc-url 的
     * 装配期 fail-fast 不会触发）。
     *
     * @return 六环境变量齐备为 true
     */
    static boolean envReady() {
        return API_KEY != null && !API_KEY.isBlank() && BASE_URL != null && !BASE_URL.isBlank()
                && MODEL != null && !MODEL.isBlank()
                && PG_URL != null && !PG_URL.isBlank() && PG_USER != null && !PG_USER.isBlank()
                && PG_PASSWORD != null && !PG_PASSWORD.isBlank();
    }

    /**
     * 真模型调用 skill_invoke → skill_usage 遥测行出现且 use_count ≥ 1
     * （可丢弃通道异步落库，有界轮询 20s）。
     *
     * @throws Exception 模型调用或断言失败
     */
    @Test
    void realSkillInvokeCall_bumpsSkillUsageTelemetry() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(PG_URL, PG_USER, PG_PASSWORD);
        dataSource.setDriverClassName("org.postgresql.Driver");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String skillId = UUID.randomUUID().toString();
        // 技能名带时间戳：agent_skills 有 unique(name,source)，裸固定名在前次异常退出
        // 留行后重跑即撞唯一冲突（自伤型红）；时间戳名让 setup 幂等可重跑
        String skillName = SKILL_NAME + "-" + System.currentTimeMillis();
        String sessionId = "e2e-skl-usage-" + System.currentTimeMillis();
        jdbc.update("INSERT INTO agent_skills (id, name, source, description, prompt, tenant_id, "
                + "is_active, created_at, updated_at) VALUES (?, ?, 'manual', 'e2e 遥测技能', "
                + "'回答以 E2E-USAGE-OK 开头', 'default-user', true, now(), now())", skillId, skillName);
        try {
            HttpResponse<String> response = postRun(sessionId,
                    "请调用 skill_invoke 工具运行技能 " + skillName + "（技能名参数传 " + skillName
                            + "）。必须真实调用工具，不要凭空编造。",
                    Duration.ofSeconds(240));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).as("真模型真实调用了 skill_invoke（遥测由 tool_call chunk"
                    + "触发，与 invoke 成败无关；若此处失败，先检查模型是否未调用工具或"
                    + "reasoning 占用了 content）").contains("\"toolName\":\"skill_invoke\"");
            OptionalInt useCount = awaitBumpedUseCount(jdbc, skillId);
            assertThat(useCount).as("真实 tool_call chunk 应命中 skill_usage 遥测 upsert"
                    + "（可丢弃通道异步落库，有界轮询 20s 未见行）").isPresent();
            assertThat(useCount.orElseThrow()).isGreaterThanOrEqualTo(1);
        } finally {
            // 清理（e2e 会话数据不留库——先例 DaRecordRealLlmE2eTest：记录面副产品
            // workflows/workflow_logs 及模型行为可能触发的 memory/report，一并清）。
            // writer 200ms 批节拍异步落库：先等终态行到位再删，否则尾部事件落成孤儿行（aws 首跑实测 1 行）
            awaitWorkflowTerminal(jdbc, sessionId);
            jdbc.update("DELETE FROM skill_usage WHERE skill_id = ?", skillId);
            try {
                jdbc.update("DELETE FROM agent_skills WHERE id = ?", skillId);
            } catch (DataAccessException ex) {
                // 极晚遥测落库与清理竞态时 FK 拒删——留行无害（下次对账/手工清），不遮断言失败
            }
            jdbc.update("DELETE FROM workflow_logs WHERE workflow_id IN "
                    + "(SELECT id FROM workflows WHERE session_id = ?)", sessionId);
            jdbc.update("DELETE FROM reports WHERE session_id = ?", sessionId);
            jdbc.update("DELETE FROM session_memory WHERE session_id = ?", sessionId);
            jdbc.update("DELETE FROM workflows WHERE session_id = ?", sessionId);
        }
    }

    private static OptionalInt awaitBumpedUseCount(JdbcTemplate jdbc, String skillId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000L;
        while (System.currentTimeMillis() < deadline) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT use_count FROM skill_usage WHERE skill_id = ?", skillId);
            if (!rows.isEmpty() && rows.get(0).get("use_count") instanceof Number count) {
                return OptionalInt.of(count.intValue());
            }
            Thread.sleep(500L);
        }
        return OptionalInt.empty();
    }

    private static void awaitWorkflowTerminal(JdbcTemplate jdbc, String sessionId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            List<String> statuses = jdbc.queryForList(
                    "SELECT status FROM workflows WHERE session_id = ?", String.class, sessionId);
            if (!statuses.isEmpty() && statuses.stream().noneMatch("running"::equals)) {
                // 终态行已落；再让一个批节拍，吸收与终态同批/后批的尾部日志事件
                Thread.sleep(500L);
                return;
            }
            Thread.sleep(300L);
        }
    }

    private HttpResponse<String> postRun(String sessionId, String input, Duration timeout) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"" + sessionId + "\",\"input\":\"" + input + "\"}"))
                .build();
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
                .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
