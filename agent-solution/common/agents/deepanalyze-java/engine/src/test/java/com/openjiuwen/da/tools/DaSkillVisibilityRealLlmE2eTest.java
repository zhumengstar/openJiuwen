/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 技能可见性的真实模型端到端测试：预置技能目录后，任务 agent 在装配期通过本地系统操作通道注册技能，
 * 并验证任务内调用 list_skills 能看到该技能，确认落盘技能无需额外操作即可生效。
 *
 * <p>预置目录的合法性：本测试未配置共享 PG，物化器作为 ObjectProvider 可选依赖不会激活，
 * 因此不会执行对账清除（removeDirectoriesWithoutEffectiveRow）；目录在类加载期写入临时目录，
 * 并通过系统属性注入 Spring 占位符。若注册失败，技能工具整族不上架，list_skills 不会被调用而导致测试失败，
 * 应用日志中的 skill subsystem WARN 可用于定位注册原因。</p>
 *
 * <p>Env（类级 @EnabledIf，先于 Spring 上下文）：
 * OPENJIUWEN_API_KEY／OPENJIUWEN_BASE_URL／OPENJIUWEN_MODEL。</p>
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
                "deepanalyze.skills.local-fallback-dir=${da.e2e.skills.dir}"})
@org.junit.jupiter.api.condition.EnabledIf(
        "com.openjiuwen.da.tools.DaSkillVisibilityRealLlmE2eTest#envReady")
class DaSkillVisibilityRealLlmE2eTest {
    private static final String API_KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE_URL = System.getenv("OPENJIUWEN_BASE_URL");
    private static final String MODEL = System.getenv("OPENJIUWEN_MODEL");
    private static final String SKILL_NAME = "skl-e2e-visibility";
    private static final String SKILLS_DIR_PROPERTY = "da.e2e.skills.dir";

    static {
        // 类加载期建目录写系统属性（Spring 占位符消费面）——@EnabledIf 关态类也加载，
        // 建临时目录无副作用；临时目录由 JVM 管理且测试不主动清理，保留现场便于复核
        try {
            Path dir = Files.createTempDirectory("da-skill-visibility-e2e");
            Path skillDir = dir.resolve(SKILL_NAME);
            Files.createDirectories(skillDir);
            Files.writeString(skillDir.resolve("SKILL.md"),
                    "---\nname: " + SKILL_NAME + "\ndescription: e2e 可见性探针技能\n---\n\n"
                            + "# e2e visibility skill\n\n端到端测试用技能，内容无关紧要。\n",
                    StandardCharsets.UTF_8);
            System.setProperty(SKILLS_DIR_PROPERTY, dir.toString());
        } catch (IOException ex) {
            throw new IllegalStateException("prepare skills dir failed", ex);
        }
    }

    @LocalServerPort
    private int port;

    /**
     * 类级门控（先于 Spring 上下文构建）。
     *
     * @return 三环境变量齐备为 true
     */
    static boolean envReady() {
        return API_KEY != null && !API_KEY.isBlank() && BASE_URL != null && !BASE_URL.isBlank()
                && MODEL != null && !MODEL.isBlank();
    }

    /**
     * 真模型任务内调用 list_skills：预置技能可见（toolCalls 里出现 list_skills
     * 且其输出含技能名）。
     *
     * @throws Exception 模型调用或断言失败
     */
    @Test
    void materializedSkillDirVisibleToRealLlmTask() throws Exception {
        String sessionId = "e2e-skl-vis-" + System.currentTimeMillis();
        HttpResponse<String> response = postRun(sessionId,
                "请调用 list_skills 工具（不需要参数）查看当前可用技能列表，然后回答：一共有几个技能？"
                        + "第一个技能的名字是什么？必须真实调用工具，不要凭空编造。",
                Duration.ofSeconds(240));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"completed\"");
        assertThat(response.body()).as("真模型应真实调用 list_skills；若未调用，需检查工具调用是否被正确保留，"
                + "以及技能注册是否失败导致技能工具未上架（可查看应用日志中的 skill subsystem WARN）")
                .contains("\"toolName\":\"list_skills\"");
        assertThat(response.body()).as("预置技能目录应对任务运行时可见，确认技能落盘后即可生效")
                .contains(SKILL_NAME);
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
