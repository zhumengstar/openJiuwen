/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.assembly;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Issue 275 单元测试：logInstanceReady 日志字段完整性 + null 安全.
 *
 * <p>验证：
 * <ul>
 *     <li>日志输出包含全部 7 个字段：scenario, workspace, maxIterations, model, backend.apiBase, initialized</li>
 *     <li>日志不包含 apiKey（凭据不泄漏）</li>
 *     <li>DeepAgentProperties.getModel() 或 getBackend() 为 null 时不抛 NPE</li>
 *     <li>DeepAgentProperties 本身为 null 时不抛 NPE</li>
 * </ul>
 *
 * <p>通过反射调用 {@link EdpaMultiInstanceAssembler} 的私有方法 {@code logInstanceReady}，
 * 并使用 {@link ListAppender} 捕获日志输出进行断言。</p>
 */
@DisplayName("Issue 275: logInstanceReady 日志字段完整性 + null 安全")
class LogInstanceReadyTest {
    private static final Logger logger = getLogger();

    private ListAppender<ILoggingEvent> appender;

    private static Logger getLogger() {
        org.slf4j.Logger slf4jLogger = LoggerFactory.getLogger(EdpaMultiInstanceAssembler.class);
        if (slf4jLogger instanceof Logger logbackLogger) {
            return logbackLogger;
        }
        throw new IllegalStateException(
                "Expected logback Logger but got: " + slf4jLogger.getClass().getName());
    }

    @BeforeEach
    void setup() {
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    @DisplayName("日志输出包含全部字段：scenario, workspace, maxIterations, model, backend.apiBase, initialized")
    void logInstanceReady_allFieldsPresent() {
        // 构建 MergedConfig，包含完整的 model 和 backend 配置
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/code");
        config.setMaxIterations(25);

        DeepAgentProperties deepProps = new DeepAgentProperties();
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel("deepseek-v4-pro");
        deepProps.setModel(modelConfig);

        EdpaSpringBootConfig.BackendConfig backendConfig = new EdpaSpringBootConfig.BackendConfig();
        backendConfig.setApiBase("http://localhost:8080/v1");
        backendConfig.setApiKey("sk-secret-key-12345");
        deepProps.setBackend(backendConfig);

        InstanceConfigMerger.MergedConfig merged =
                new InstanceConfigMerger.MergedConfig(config, deepProps, "workspaces/code-assistant");

        EdpaExtHandler.InitResult initResult = createMockInitResult(true);

        invokeLogInstanceReady("code-assistant", merged, initResult);

        List<ILoggingEvent> events = appender.list;
        assertEquals(1, events.size());
        String formattedMessage = events.get(0).getFormattedMessage();

        // 验证 [EDPA-MULTI] 前缀
        assertTrue(formattedMessage.contains("[EDPA-MULTI]"),
                "日志应包含 [EDPA-MULTI] 前缀: " + formattedMessage);

        // 验证实例名
        assertTrue(formattedMessage.contains("instance 'code-assistant'"),
                "日志应包含实例名: " + formattedMessage);

        // 验证 scenario 字段
        assertTrue(formattedMessage.contains("scenario=scenarios/code"),
                "日志应包含 scenario 字段: " + formattedMessage);

        // 验证 workspace 字段
        assertTrue(formattedMessage.contains("workspace=workspaces/code-assistant"),
                "日志应包含 workspace 字段: " + formattedMessage);

        // 验证 maxIterations 字段
        assertTrue(formattedMessage.contains("maxIterations=25"),
                "日志应包含 maxIterations 字段: " + formattedMessage);

        // 验证 model 字段
        assertTrue(formattedMessage.contains("model=deepseek-v4-pro"),
                "日志应包含 model 字段: " + formattedMessage);

        // 验证 backend.apiBase 字段
        assertTrue(formattedMessage.contains("backend.apiBase=http://localhost:8080/v1"),
                "日志应包含 backend.apiBase 字段: " + formattedMessage);

        // 验证 initialized 字段
        assertTrue(formattedMessage.contains("initialized=true"),
                "日志应包含 initialized 字段: " + formattedMessage);

        // 验证不泄漏 apiKey
        assertFalse(formattedMessage.contains("sk-secret-key-12345"),
                "日志不应包含 apiKey 凭据: " + formattedMessage);
        assertFalse(formattedMessage.contains("apiKey"),
                "日志不应包含 apiKey 字段名: " + formattedMessage);
    }

    @Test
    @DisplayName("initialized=false 时日志正确反映未初始化状态")
    void logInstanceReady_initializedFalse_reflectedInLog() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/data");
        config.setMaxIterations(10);

        DeepAgentProperties deepProps = new DeepAgentProperties();
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel("qwen-max");
        deepProps.setModel(modelConfig);

        EdpaSpringBootConfig.BackendConfig backendConfig = new EdpaSpringBootConfig.BackendConfig();
        backendConfig.setApiBase("https://api.example.com/v1");
        deepProps.setBackend(backendConfig);

        InstanceConfigMerger.MergedConfig merged =
                new InstanceConfigMerger.MergedConfig(config, deepProps, "workspaces/data-assistant");

        EdpaExtHandler.InitResult initResult = createMockInitResult(false);

        invokeLogInstanceReady("data-assistant", merged, initResult);

        List<ILoggingEvent> events = appender.list;
        assertEquals(1, events.size());
        String formattedMessage = events.get(0).getFormattedMessage();

        assertTrue(formattedMessage.contains("initialized=false"),
                "日志应反映 initialized=false: " + formattedMessage);
    }

    @Test
    @DisplayName("DeepAgentProperties 为 null 时不抛 NPE，model 和 apiBase 输出 null")
    void logInstanceReady_nullDeepProps_noNpe() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/test");
        config.setMaxIterations(15);

        InstanceConfigMerger.MergedConfig merged =
                new InstanceConfigMerger.MergedConfig(config, null, "workspaces/test");

        EdpaExtHandler.InitResult initResult = createMockInitResult(true);

        invokeLogInstanceReady("test-agent", merged, initResult);

        List<ILoggingEvent> events = appender.list;
        assertEquals(1, events.size());
        String formattedMessage = events.get(0).getFormattedMessage();

        // model 和 apiBase 应为 null，不抛 NPE
        assertTrue(formattedMessage.contains("model=null"),
                "model 为 null 时应输出 model=null: " + formattedMessage);
        assertTrue(formattedMessage.contains("backend.apiBase=null"),
                "backend 为 null 时应输出 backend.apiBase=null: " + formattedMessage);
        assertTrue(formattedMessage.contains("maxIterations=15"),
                "maxIterations 应正常输出: " + formattedMessage);
    }

    @Test
    @DisplayName("DeepAgentProperties.getModel() 为 null 时不抛 NPE，model 输出 null")
    void logInstanceReady_nullModel_noNpe() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/no-model");
        config.setMaxIterations(5);

        DeepAgentProperties deepProps = new DeepAgentProperties();
        // model 未设置 → getModel() 返回 null
        EdpaSpringBootConfig.BackendConfig backendConfig = new EdpaSpringBootConfig.BackendConfig();
        backendConfig.setApiBase("http://localhost:9090/v1");
        deepProps.setBackend(backendConfig);

        InstanceConfigMerger.MergedConfig merged =
                new InstanceConfigMerger.MergedConfig(config, deepProps, "workspaces/no-model");

        EdpaExtHandler.InitResult initResult = createMockInitResult(true);

        invokeLogInstanceReady("no-model-agent", merged, initResult);

        List<ILoggingEvent> events = appender.list;
        assertEquals(1, events.size());
        String formattedMessage = events.get(0).getFormattedMessage();

        assertTrue(formattedMessage.contains("model=null"),
                "model 为 null 时应输出 model=null: " + formattedMessage);
        assertTrue(formattedMessage.contains("backend.apiBase=http://localhost:9090/v1"),
                "apiBase 应正常输出: " + formattedMessage);
    }

    @Test
    @DisplayName("DeepAgentProperties.getBackend() 为 null 时不抛 NPE，apiBase 输出 null")
    void logInstanceReady_nullBackend_noNpe() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/no-backend");
        config.setMaxIterations(8);

        DeepAgentProperties deepProps = new DeepAgentProperties();
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel("gpt-4o");
        deepProps.setModel(modelConfig);
        // backend 未设置 → getBackend() 返回 null

        InstanceConfigMerger.MergedConfig merged =
                new InstanceConfigMerger.MergedConfig(config, deepProps, "workspaces/no-backend");

        EdpaExtHandler.InitResult initResult = createMockInitResult(true);

        invokeLogInstanceReady("no-backend-agent", merged, initResult);

        List<ILoggingEvent> events = appender.list;
        assertEquals(1, events.size());
        String formattedMessage = events.get(0).getFormattedMessage();

        assertTrue(formattedMessage.contains("model=gpt-4o"),
                "model 应正常输出: " + formattedMessage);
        assertTrue(formattedMessage.contains("backend.apiBase=null"),
                "backend 为 null 时应输出 backend.apiBase=null: " + formattedMessage);
    }

    // ===== 辅助方法 =====

    /**
     * 通过反射调用私有方法 logInstanceReady.
     *
     * @param name       实例名
     * @param merged     合并后配置
     * @param initResult 初始化结果
     */
    private static void invokeLogInstanceReady(String name,
            InstanceConfigMerger.MergedConfig merged, EdpaExtHandler.InitResult initResult) {
        try {
            Method method = EdpaMultiInstanceAssembler.class.getDeclaredMethod(
                    "logInstanceReady", String.class,
                    InstanceConfigMerger.MergedConfig.class,
                    EdpaExtHandler.InitResult.class);
            method.setAccessible(true);
            method.invoke(null, name, merged, initResult);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("logInstanceReady 方法不存在", e);
        } catch (InvocationTargetException e) {
            // 解包反射调用目标异常
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw new IllegalStateException("logInstanceReady 调用异常", cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("logInstanceReady 不可访问", e);
        }
    }

    /**
     * 创建 mock InitResult.
     *
     * @param initialized DeepAgent 是否已初始化
     * @return mock InitResult
     */
    private static EdpaExtHandler.InitResult createMockInitResult(boolean initialized) {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(initialized);
        return initResult;
    }
}
