/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.config.EngineConfigTranslator;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.interrupt.ConfirmOutcome;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionAskInterruptMapper;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionConfirmResume;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.ToolPermissionHost;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 确认弹窗上的取消，用真实的权限 Rail 跑完整的 agent 循环。
 *
 * <p>要锁住的是用户可见的结果：取消那一轮不执行命令、不再调用模型；紧接着的新提问正常到达模型，
 * 不会被残留的挂起中断当作恢复输入吞掉，模型收到的消息里那次工具调用也有结果。只看单元层面的
 * 拒绝与强制结束请求证明不了这一点——劫持发生在下一轮 core 的恢复分支里。</p>
 *
 * @since 0.1.2
 */
class GuardrailCancelFlowTest {
    private static final String PROVIDER = "GuardrailCancelFlow";

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();

    private static final List<List<BaseMessage>> MODEL_CALLS = new CopyOnWriteArrayList<>();

    private static final AtomicInteger TOOL_RUNS = new AtomicInteger();

    private String agentId;

    private String sessionId;

    GuardrailCancelFlowTest() {
        if (REGISTERED.compareAndSet(false, true)) {
            Model.registerFactory(new FakeModelFactory());
        }
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        Runner.setConfig(RunnerConfig.DEFAULT);
        MODEL_CALLS.clear();
        TOOL_RUNS.set(0);
    }

    @AfterEach
    void cleanup() {
        // 每个用例都经 newAgent 注册工具、创建会话；未走到那一步时没有可清理的东西
        if (agentId != null) {
            Runner.resourceMgr().removeTool("bash_tool", agentId, TagMatchStrategy.ALL, true);
        }
        if (sessionId != null) {
            CheckpointerFactory.getCheckpointer().release(sessionId);
        }
    }

    @Test
    void cancelEndsTheTaskAndTheNextQuestionIsAnswered() throws InterruptedException {
        ReActAgent agent = newAgent("cancel");
        assertThat(isInterrupt(runTurn(agent, "clean the temp dir"))).as("第 1 轮护栏请求确认").isTrue();

        int callsBeforeCancel = MODEL_CALLS.size();
        List<Object> cancelTurn = runTurn(agent, resumeWith("cancel"));

        assertThat(isInterrupt(cancelTurn)).as("取消后不再弹窗").isFalse();
        assertThat(TOOL_RUNS.get()).as("命令没有执行").isZero();
        assertThat(MODEL_CALLS.size()).as("取消那一轮不调用模型").isEqualTo(callsBeforeCancel);

        List<Object> nextTurn = runTurn(agent, "what is the weather");

        assertThat(isInterrupt(nextTurn)).as("新提问没有被挂起中断劫持").isFalse();
        List<BaseMessage> seen = MODEL_CALLS.get(MODEL_CALLS.size() - 1);
        assertThat(seen)
                .anyMatch(m -> m instanceof UserMessage && "what is the weather".equals(m.getContentAsString()));
        assertThat(danglingToolCalls(seen)).as("工具调用都有结果，模型接口不会拒绝").isEmpty();
    }

    @Test
    void rejectRefusesTheCallButLetsTheModelContinue() throws InterruptedException {
        ReActAgent agent = newAgent("reject");
        assertThat(isInterrupt(runTurn(agent, "clean the temp dir"))).isTrue();

        int callsBeforeReject = MODEL_CALLS.size();
        List<Object> rejectTurn = runTurn(agent, resumeWith("reject"));

        assertThat(isInterrupt(rejectTurn)).isFalse();
        assertThat(TOOL_RUNS.get()).isZero();
        // 与取消的唯一差别：拒绝后模型继续跑，拿到拒绝结果再作答
        assertThat(MODEL_CALLS.size()).as("拒绝后模型继续").isGreaterThan(callsBeforeReject);
    }

    private ReActAgent newAgent(String name) {
        agentId = "guardrail-" + name + "-agent";
        sessionId = "guardrail-" + name + "-session";
        ReActAgent agent = new ReActAgent(AgentCard.builder().id(agentId).name(agentId).description("flow").build());
        agent.configure(ReActAgentConfig.builder()
                .promptTemplate(List.of(Map.of("role", "system", "content", "flow test")))
                .maxIterations(4).build()
                .configureModelClient(PROVIDER, "key", "mirror://guardrail-cancel", "flow-model", false));

        ToolCard card = ToolCard.builder().id("bash_tool").name("bash").description("shell")
                .inputParams(Map.of("type", "object", "properties", Map.of("command", Map.of("type", "string")),
                        "required", List.of("command")))
                .build();
        Tool bash = new LocalFunction(card, (inputs, kwargs) -> {
            TOOL_RUNS.incrementAndGet();
            return "ran " + inputs.get("command");
        });
        Runner.resourceMgr().addTool(bash, agent.getCard().getId());
        agent.getAbilityManager().add(bash.getCard());

        Map<String, Object> snapshot = EngineConfigTranslator.toSnapshot(
                ToolGuardrailConfig.builder().enabled(true).defaults("ask").tools(Map.of("bash", "ask")).build());
        PermissionEngine engine = new PermissionEngine(snapshot, null, null, null);
        ToolPermissionHost host = new ToolPermissionHost();
        host.setPermissionsSnapshotSupplier(() -> snapshot);
        host.setWorkspaceDirResolver(() -> null);
        agent.registerRail(new GuardrailPermissionRail(engine, host,
                new PermissionAskInterruptMapper(engine, GuardrailAuditListener.noop(), RiskHintResolver.defaults())));
        return agent;
    }

    private static InteractiveInput resumeWith(String action) {
        ConfirmOutcome outcome = PermissionConfirmResume.accept(Map.of("action", action, "tool_call_id",
                FakeModelClient.CALL_ID));
        assertThat(outcome).isInstanceOf(ConfirmOutcome.Proceed.class);
        InteractiveInput input = new InteractiveInput();
        if (outcome instanceof ConfirmOutcome.Proceed proceed) {
            input.setUserInputs(proceed.resumeInputs());
        }
        return input;
    }

    private List<Object> runTurn(ReActAgent agent, Object query) throws InterruptedException {
        CountDownLatch persisted = new CountDownLatch(1);
        AgentSessionApi session = new AgentSession(sessionId, null, agent.getCard()) {
            @Override
            public void commit() {
                super.commit();
                persisted.countDown();
            }
        };
        Iterator<Object> chunks = agent.stream(Map.of("query", query, "conversation_id", sessionId), session,
                List.of(StreamMode.OUTPUT));
        List<Object> out = new ArrayList<>();
        chunks.forEachRemaining(out::add);
        // Commit is the streaming checkpoint boundary in the current Core API.
        assertThat(persisted.await(5, TimeUnit.SECONDS)).as("本轮会话检查点已保存").isTrue();
        return out;
    }

    private static boolean isInterrupt(List<Object> chunks) {
        return chunks.stream().anyMatch(c -> c instanceof OutputSchema s
                && com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERACTION.equals(s.getType()));
    }

    private static Set<String> danglingToolCalls(List<BaseMessage> messages) {
        Set<String> open = new HashSet<>();
        for (BaseMessage message : messages) {
            if (message instanceof AssistantMessage assistant && assistant.getToolCalls() != null) {
                assistant.getToolCalls().forEach(call -> open.add(call.getId()));
            }
            if (message instanceof ToolMessage tool) {
                open.remove(tool.getToolCallId());
            }
        }
        return open;
    }

    private static final class FakeModelFactory implements Model.ModelClientFactory {
        @Override
        public String providerName() {
            return PROVIDER;
        }

        @Override
        public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            return new FakeModelClient(modelConfig, clientConfig);
        }
    }

    /** First question asks for a shell call; anything else gets a plain answer. */
    private static final class FakeModelClient extends BaseModelClient {
        static final String CALL_ID = "call-1";

        FakeModelClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            super(modelConfig, clientConfig);
        }

        private AssistantMessage answer(Object messages) {
            List<BaseMessage> list = new ArrayList<>();
            if (messages instanceof List<?> raw) {
                raw.forEach(item -> {
                    if (item instanceof BaseMessage message) {
                        list.add(message);
                    }
                });
            }
            MODEL_CALLS.add(list);
            BaseMessage last = list.isEmpty() ? null : list.get(list.size() - 1);
            if (last instanceof UserMessage && "clean the temp dir".equals(last.getContentAsString())) {
                return AssistantMessage.builder().content("").toolCalls(List.of(ToolCall.builder().id(CALL_ID)
                        .name("bash").arguments("{\"command\":\"echo cleaning\"}").build())).build();
            }
            return new AssistantMessage("answer");
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP, String model,
                Integer maxTokens, String stop, BaseOutputParser outputParser, Float timeout,
                Map<String, Object> kwargs) {
            return answer(messages);
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser outputParser, Float timeout,
                Map<String, Object> kwargs) {
            AssistantMessage message = answer(messages);
            return List.of(AssistantMessageChunk.builder().content(message.getContent())
                    .toolCalls(message.getToolCalls()).build()).iterator();
        }

        @Override
        public ImageGenerationResponse generateImage(List<UserMessage> messages, String model, String size,
                String negativePrompt, int n, boolean promptExtend, boolean watermark, int seed,
                Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AudioGenerationResponse generateSpeech(List<UserMessage> messages, String model, String voice,
                String languageType, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VideoGenerationResponse generateVideo(List<UserMessage> messages, String imgUrl, String audioUrl,
                String model, String size, String resolution, int duration, boolean promptExtend, boolean watermark,
                String negativePrompt, Integer seed, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }
    }
}
