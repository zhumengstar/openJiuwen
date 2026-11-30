/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.acceptance;

import com.openjiuwen.example.edpasandbox.support.A2aServiceClient;
import com.openjiuwen.example.edpasandbox.support.FakeJiuwenBox;
import com.openjiuwen.example.edpasandbox.support.LogTailProbe;
import com.openjiuwen.example.edpasandbox.support.SutStack;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * FEAT-049 黑盒验收基类：拉起 FakeJiuwenBox（沙箱后端桩）与 edp-agent-engine（SUT），
 * 提供 A2A 驱动与日志探针。
 *
 * <p>运行前置（见 README）：(1) 已 {@code mvn package} 产出 engine fat jar；(2) 已配真实
 * DeepSeek LLM（{@code EDP_AGENT_MODEL_API_KEY}/{@code EDP_AGENT_MODEL_BASE_URL}）。</p>
 *
 * @since 0.1.2
 */
@Tag("feat-049")
public abstract class SandboxAcceptanceBase {
    /** FakeJiuwenBox（沙箱后端桩）监听端口。 */
    protected static final int FAKE_JIUWENBOX_PORT = 18321;

    /** SUT（edp-agent-engine）监听端口。 */
    protected static final int SUT_PORT = 8190;

    /** 沙箱后端桩实例。 */
    protected static FakeJiuwenBox fakeJiuwenBox;

    /** SUT 生命周期管理实例。 */
    protected static SutStack sutStack;

    /** A2A 验收驱动实例。 */
    protected static A2aServiceClient a2a;

    /** SUT 日志探针实例。 */
    protected static LogTailProbe logProbe;

    @BeforeAll
    static void startStack() {
        fakeJiuwenBox = new FakeJiuwenBox(FAKE_JIUWENBOX_PORT);
        fakeJiuwenBox.start();

        Path jar = engineJar();
        Path logFile = Path.of("target", "sut-logs", "edp-agent-engine.log");
        sutStack = new SutStack(jar, Path.of(".").toAbsolutePath(), logFile)
                .withBaseEnv(llmEnv());
        sutStack.start(Map.of(
                "EDPA_SANDBOX_ENABLED", "true",
                "EDPA_SANDBOX_SERVICE_URL", "http://127.0.0.1:" + FAKE_JIUWENBOX_PORT,
                "EDPA_SANDBOX_FALLBACK_MODE", "fail",
                "SERVER_PORT", String.valueOf(SUT_PORT)));

        a2a = new A2aServiceClient("http://127.0.0.1:" + SUT_PORT);
        logProbe = new LogTailProbe(logFile);
    }

    @AfterAll
    static void stopStack() {
        if (sutStack != null) {
            sutStack.close();
        }
        if (fakeJiuwenBox != null) {
            fakeJiuwenBox.close();
        }
    }

    /**
     * 以 fail 策略重启 SUT（F1 等降级拒绝场景）。
     *
     * @param mode 沙箱降级模式
     */
    protected static void restartWithMode(String mode) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("EDPA_SANDBOX_ENABLED", "true");
        env.put("EDPA_SANDBOX_SERVICE_URL", "http://127.0.0.1:" + FAKE_JIUWENBOX_PORT);
        env.put("EDPA_SANDBOX_FALLBACK_MODE", mode);
        env.put("SERVER_PORT", String.valueOf(SUT_PORT));
        sutStack.restart(env);
        a2a = new A2aServiceClient("http://127.0.0.1:" + SUT_PORT);
    }

    /**
     * 生成新的会话上下文 ID。
     *
     * @return 新的 contextId
     */
    protected static String newContext() {
        return "ctx-" + UUID.randomUUID();
    }

    private static Path engineJar() {
        String prop = System.getProperty("edpa.engine.jar");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        // 默认相对 example 根：fork 的 engine fat jar（classifier=exec）
        return Path.of("../agents/edp-agent-java/engine/target/edp-agent-engine-0.1.2.jar");
    }

    private static Map<String, String> llmEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        putIfPresent(env, "EDP_AGENT_MODEL_API_KEY");
        putIfPresent(env, "EDP_AGENT_MODEL_BASE_URL");
        putIfPresent(env, "EDP_AGENT_MODEL_NAME");
        putIfPresent(env, "EDP_AGENT_MODEL_PROVIDER");
        return env;
    }

    private static void putIfPresent(Map<String, String> env, String key) {
        String value = System.getenv(key);
        if (value != null && !value.isBlank()) {
            env.put(key, value);
        }
    }
}