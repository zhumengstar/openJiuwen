/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 工作流成员 / 委托执行体：以发起方会话执行、按 id 选角色、工具按发起方会话范围收敛。
 *
 * @since 0.1.3
 */
class DaWorkflowMemberTest {
    private final DaProperties.ToolContext toolContext = new DaProperties().getToolContext();

    @Test
    void runMember_conversationAliasResolvesToCallerDuringInvokeOnly() {
        ReActAgent agent = mock(ReActAgent.class);
        DaToolContext caller = new DaToolContext("session-caller", "tenant-a", List.of("kb-1"));
        AtomicReference<String> conversation = new AtomicReference<>();
        AtomicReference<Optional<DaToolContext>> seen = new AtomicReference<>();
        when(agent.invoke(any(), isNull(AgentSession.class))).thenAnswer(invocation -> {
            Map<?, ?> inputs = invocation.getArgument(0);
            conversation.set(String.valueOf(inputs.get("conversation_id")));
            seen.set(DaToolContextRegistry.resolve(conversation.get()));
            return Map.of("output", "member-answer", "result_type", "answer");
        });

        String output = DaWorkflowRunner.runMember(agent, Optional.of(caller), "核验转账记录", null);

        assertThat(output).isEqualTo("member-answer");
        assertThat(conversation.get()).startsWith("session-caller#member-");
        assertThat(seen.get()).as("成员的工具解析到发起方会话").contains(caller);
        assertThat(DaToolContextRegistry.resolve(conversation.get())).as("执行完撤销别名").isEmpty();
    }

    @Test
    void roleOf_mapsMemberIdsToSubagentRoles() {
        assertThat(DaWorkflowRunner.roleOf("verifier")).isEqualTo("verify");
        assertThat(DaWorkflowRunner.roleOf("writer")).isEqualTo("compile");
        assertThat(DaWorkflowRunner.roleOf("coordinator")).isEqualTo("coordinator");
        assertThat(DaWorkflowRunner.roleOf("multi-angle-searcher")).isEqualTo("explore");
        assertThat(DaWorkflowRunner.roleOf("delegate")).isEqualTo("explore");
    }

    // 联网关闭后成员不能再调联网工具
    @Test
    void webOff_dropsWebTools_kbScopeKeepsKbTools() {
        List<String> scoped = DaWorkflowRunner.scopedTools(DaWorkflowRunner.MEMBER_TOOLS,
                new DaToolContext("s1", "t", List.of("kb-1"), false), toolContext);
        assertThat(scoped).doesNotContain("web_search", "wikipedia", "scholar_search")
                .contains("kb_search", "expand", "read_file", "pdf_read");
    }

    @Test
    void noKbScope_dropsKbTools_webOnKeepsWebTools() {
        List<String> scoped = DaWorkflowRunner.scopedTools(DaWorkflowRunner.MEMBER_TOOLS,
                new DaToolContext("s1", "t", List.of(), true), toolContext);
        assertThat(scoped).doesNotContain("kb_search", "doc_grep", "expand", "wiki_browse")
                .contains("web_search", "wikipedia", "read_file");
    }

    @Test
    void memberModelConfig_usesCommittedGenerationDefaults() throws ReflectiveOperationException {
        ReActAgent agent = newMemberAgent();

        assertThat(agent.getLlm().getModelConfig().getTemperature()).isEqualTo(0.3);
        assertThat(agent.getLlm().getModelConfig().getMaxTokens()).isEqualTo(4000);
    }

    @Test
    void memberSafetyBounds_excludeWriteAndOrchestrationTools() throws ReflectiveOperationException {
        assertThat(DaWorkflowRunner.MEMBER_TOOLS).hasSize(14)
                .doesNotContain("write_file", "edit_file", "bash", "powershell",
                        "workflow_run", "workflow_status", "delegate_task", "task_output",
                        "send_message", "subagent_transcript");
        Field iterationCap = DaWorkflowRunner.class.getDeclaredField("MEMBER_MAX_ITERATIONS");
        iterationCap.setAccessible(true);
        assertThat(iterationCap.getInt(null)).isEqualTo(30);
    }

    private static ReActAgent newMemberAgent() throws ReflectiveOperationException {
        Method factory = DaWorkflowRunner.class.getDeclaredMethod("buildMemberAgent",
                DaProperties.class, String.class);
        factory.setAccessible(true);
        DaProperties properties = new DaProperties();
        properties.getModel().getBackend().put("client_provider", "openai");
        properties.getModel().getBackend().put("api_key", "test-key");
        properties.getModel().getBackend().put("base_url", "http://127.0.0.1:8890/v1");
        properties.getModel().getModel().put("model", "test-model");
        Object agent = factory.invoke(null, properties, "searcher");
        if (agent instanceof ReActAgent reactAgent) {
            return reactAgent;
        }
        throw new IllegalStateException("member factory returned unexpected agent type");
    }
}
