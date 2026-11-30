/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * End-to-end runtime tests: the travel-assistant multi-agent group served by the java-runtime
 * through the A2A JSON-RPC endpoint and the {@link AgentHandler} boundary.
 *
 * <p>The scripted classifier is forced via {@code travel.demo.forceScripted} so the suite is
 * deterministic even when {@code LLM_API_KEY} is exported in the environment.</p>
 *
 * @since 0.1.1
 */
@SpringBootTest
class StudioDslMultiAgentRuntimeTest {
    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private AgentHandler handler;

    @Autowired
    private GroupStateStore store;

    private MockMvc mockMvc;

    @BeforeAll
    static void forceScriptedMode() {
        System.setProperty(LlmSupport.PROP_FORCE_SCRIPTED, "true");
    }

    @BeforeEach
    void setUp() {
        // common FEAT-003：Questioner trace / 会话变量统一经 StudioDslRedisAccess，测试须装内存 Fake
        StudioDslRedisAccess.install(new MemoryRedisClient());
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build();
    }

    @AfterEach
    void tearDownRedis() {
        StudioDslRedisAccess.uninstall();
    }

    @Test
    void a2aSendMessageReturnsTask() throws Exception {
        mockMvc.perform(post("/a2a/")
                        .contentType("application/json")
                        .content("""
                                {"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{
                                    "message":{"role":"ROLE_USER","contextId":"conv-a2a",
                                        "parts":[{"text":"帮我查一下北京到上海的机票"}]}}}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.task").exists());
    }

    @Test
    void streamQueryYieldsMultiAgentFrames() {
        List<QueryChunk> chunks = streamQuery("conv-stream", "帮我查一下北京到上海的机票");

        assertThat(chunks).isNotEmpty();
        assertThat(chunks.stream().anyMatch(this::isErrorChunk)).isFalse();
        // the handoff flow ends with the controller finish frame (code=10000)
        assertThat(chunks.stream().anyMatch(this::isFinishChunk)).isTrue();
        // plain member chunks (code=1000) flow downstream too
        assertThat(chunks.stream().anyMatch(chunk -> isCodeChunk(chunk, 1000))).isTrue();
        // W15: 脚本化子 Agent 话术必须真实到达客户端（C1 修复前 message_end.answer
        // 为空串，整个链路无渲染文本——此断言在修复前后红/绿翻转）
        assertThat(chunks.stream().anyMatch(chunk -> containsText(chunk, "已为您找到北京-上海航班"))).isTrue();
    }

    @Test
    void interruptThenResumeAcrossTwoRequests() {
        // request 1: 酒店预订工作流被 questioner 挂起 → 中断；中断事实投影为
        // QueryChunk.TYPE_INTERRUPT（FEAT-008 表面 → A2A INPUT_REQUIRED），无 error
        // 到达客户端，组状态按 conversationId 存入 store，供下一请求恢复
        List<QueryChunk> first = streamQuery("conv-resume", "帮我订一间北京的酒店");
        assertThat(first.stream().anyMatch(this::isErrorChunk)).isFalse();
        assertThat(first.stream().anyMatch(this::isInterruptChunk)).isTrue();
        AgentGroupState paused = store.take("conv-resume");
        assertThat(paused).isNotNull();
        assertThat(paused.getInterruptedAgents()).containsExactly(TravelAgentIds.MAIN_ID);
        // put it back so request 2 resumes exactly from this paused state
        store.save("conv-resume", paused);

        // request 2: same conversation id — the adapter resumes the paused group from the
        // stored state and the hotel-booking workflow completes with the finish frame
        List<QueryChunk> second = streamQuery("conv-resume", "下周三入住，住两晚");
        assertThat(second.stream().anyMatch(this::isErrorChunk)).isFalse();
        assertThat(second.stream().anyMatch(this::isFinishChunk)).isTrue();
        // W15: 渲染答案（脚本化酒店预订话术）到达客户端；原实现只有 workflow_end 回显的
        // query 出现在序列化帧里，断言话术本身在 C1 修复前不成立
        assertThat(second.stream().anyMatch(chunk -> containsText(chunk, "已受理您的酒店预订"))).isTrue();
    }

    @Test
    void handlerConfigurationDeclaresExactlyOneAgentHandlerFactoryMethod() {
        long handlerFactoryMethods = java.util.Arrays.stream(MultiAgentHandlerConfiguration.class.getDeclaredMethods())
                .filter(method -> AgentHandler.class.isAssignableFrom(method.getReturnType()))
                .count();
        assertThat(handlerFactoryMethods).isEqualTo(1);
    }

    private List<QueryChunk> streamQuery(String conversationId, String query) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(conversationId);
        request.setMessages(List.of(Map.of("role", "user", "content", query)));
        List<QueryChunk> chunks = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        handler.streamQuery(request, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable throwable) {
                errors.add(throwable);
            }

            @Override
            public void onComplete() {
            }
        });
        assertThat(errors).isEmpty();
        return chunks;
    }

    private boolean isFinishChunk(QueryChunk chunk) {
        return isCodeChunk(chunk, StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
    }

    private boolean isInterruptChunk(QueryChunk chunk) {
        return QueryChunk.TYPE_INTERRUPT.equals(chunk.getType());
    }

    private boolean isCodeChunk(QueryChunk chunk, int code) {
        if (!(chunk.getData() instanceof Map<?, ?> envelope)) {
            return false;
        }
        return envelope.get("data") instanceof StreamData data && data.getCode() == code;
    }

    private boolean isErrorChunk(QueryChunk chunk) {
        return QueryChunk.TYPE_ERROR.equals(chunk.getType());
    }

    private boolean containsText(QueryChunk chunk, String pattern) {
        if (!(chunk.getData() instanceof Map<?, ?> envelope)) {
            return false;
        }
        Object data = envelope.get("data");
        if (data instanceof StreamData streamData) {
            return String.valueOf(streamData.getData()).contains(pattern);
        }
        return String.valueOf(data).contains(pattern);
    }
}
