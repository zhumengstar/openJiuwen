/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.swarm.server.agent.SwarmOpenAiCompatibleModelClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import com.openjiuwen.swarm.server.agent.SwarmAgentFactory;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class RuntimePromptRequestTest {
    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void clearRegistry() {
        RuntimePromptContextRegistry.clear();
    }

    @BeforeEach
    void registerSwarmModelProvider() {
        SwarmAgentFactory.ensureSwarmModelProviderRegistered();
    }

    @Test
    void outgoingModelRequestContainsStableAndDynamicSectionsAndUsesProviderSamplingDefaults() {
        String sessionId = "session-prompt";
        Path project = temporaryDirectory.resolve("project");
        Path workspace = temporaryDirectory.resolve("agent/workspace");
        RuntimePromptContextRegistry.put(new RuntimePromptContext(sessionId, "MiniMax-M3",
                List.of("MiniMax-M3", "another-model"), "agent", "work", "en", "web",
                project, workspace, temporaryDirectory.resolve("config"), workspace.resolve("skills")));

        ModelCallInputs inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new SystemMessage(SwarmPromptTemplates.identityAndTaskExecution(), "jiuwenswarm.identity"),
                new UserMessage("what's the date today?")))).build();
        AgentCallbackContext context = AgentCallbackContext.builder().inputs(inputs).build();
        context.setSession(session(sessionId));
        new RuntimePromptRail(Clock.fixed(Instant.parse("2026-09-01T02:47:07Z"), ZoneId.of("UTC")),
                ZoneId.of("Asia/Shanghai")).beforeModelCall(context);
        new ResponsePromptRail().beforeModelCall(context);

        InspectableClient client = new InspectableClient(
                ModelRequestConfig.builder().modelName("MiniMax-M3").build(),
                ModelClientConfig.builder().clientProvider(SwarmOpenAiCompatibleModelClient.PROVIDER_NAME)
                        .apiKey("test-key").apiBase("http://127.0.0.1:1/v1").build());
        Map<String, Object> request = client.parameters(inputs.getMessages());

        assertThat(request).doesNotContainKeys("temperature", "top_p");
        assertThat(request).containsEntry("reasoning_split", true)
                .doesNotContainKey("extra_body");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) request.get("messages");
        String systemPrompt = messages.stream().filter(message -> "system".equals(message.get("role")))
                .map(message -> String.valueOf(message.get("content"))).reduce("", (left, right) -> left + "\n" + right);
        assertThat(systemPrompt)
                .contains("# 身份", "# 任务执行策略", "# 输入说明", "# 输出规则")
                .contains("# 当前日期与时间", "当前日期：2026-09-01", "当前时区：Asia/Shanghai")
                .contains("# 运行时状态", "当前模型：MiniMax-M3", "当前模式：agent", "当前语言：en", "当前渠道：web")
                .contains("# 运行环境", "Java 运行时")
                .contains("read_file、write_file、list_files", "tests/logic.test.js", "列根目录用 .",
                        "仅在用户授权后初始化 Git", "不要重复添加项目目录名")
                .contains("# 工作空间与文件操作边界", project.toAbsolutePath().normalize().toString(),
                        workspace.toAbsolutePath().normalize().toString());
    }

    @Test
    void teamMemberConversationUsesParentSessionRuntimeContext() {
        String sessionId = "session-team-prompt";
        Path project = temporaryDirectory.resolve("team-project");
        RuntimePromptContextRegistry.put(new RuntimePromptContext(sessionId, "MiniMax-M3",
                List.of("MiniMax-M3"), "team", "work", "zh-CN", "web",
                project, temporaryDirectory.resolve("workspace"), temporaryDirectory.resolve("config"),
                temporaryDirectory.resolve("skills")));

        ModelCallInputs inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage("coordinate the team")))).build();
        AgentCallbackContext context = AgentCallbackContext.builder().inputs(inputs).build();
        context.setSession(session(sessionId + "-team-team-leader"));

        new RuntimePromptRail(Clock.fixed(Instant.parse("2026-09-01T02:47:07Z"), ZoneId.of("UTC")),
                ZoneId.of("Asia/Shanghai")).beforeModelCall(context);

        String systemPrompt = inputs.getMessages().stream().filter(SystemMessage.class::isInstance)
                .map(message -> String.valueOf(((SystemMessage) message).getContent()))
                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(systemPrompt).contains("当前模型：MiniMax-M3", "当前模式：team", project.toString());
    }

    private static AgentSessionApi session(String sessionId) {
        return new AgentSessionApi() {
            @Override
            public String getSessionId() {
                return sessionId;
            }

            @Override
            public Object getState(String key) {
                return null;
            }

            @Override
            public void updateState(Map<String, Object> state) {
            }

            @Override
            public void writeStream(Object data) {
            }

            @Override
            public java.util.Iterator<Object> streamIterator() {
                return java.util.List.of().iterator();
            }
        };
    }

    private static final class InspectableClient extends SwarmOpenAiCompatibleModelClient {
        private InspectableClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            super(modelConfig, clientConfig);
        }

        private Map<String, Object> parameters(List<Object> messages) {
            // Core consumes KV-cache kwargs in-place, as on its production request path.
            return buildRequestParams(messages, List.of(), null, null, null, null, null, true, new HashMap<>());
        }
    }
}
