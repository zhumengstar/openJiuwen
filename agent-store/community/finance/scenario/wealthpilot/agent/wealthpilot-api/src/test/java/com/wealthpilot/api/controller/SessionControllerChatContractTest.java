/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ChatCommand;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.ReasoningEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.domain.entity.CustomerMemory;
import com.wealthpilot.domain.entity.Message;
import com.wealthpilot.domain.entity.Session;
import com.wealthpilot.domain.service.MemoryExtractor;
import com.wealthpilot.domain.store.MemoryStore;
import com.wealthpilot.domain.store.MessageStore;
import com.wealthpilot.domain.store.SessionStore;
import com.wealthpilot.mcp.McpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SessionController chat 契约测试（任务清单：MockMvc + 假 AgentRuntime 注入 Flux.just 脚本事件——
 * 404 会话/409 归档/404 客户分支、user+assistant 落库字段断言〔final 覆盖 text、reasoning 拼接、
 * tool_calls 数组〕、done 帧收尾、memory 提取触发；另覆盖线程池拒绝→503 与其余契约端点）。
 *
 * <p>standaloneSetup 手工装配 SNAKE_CASE mapper（生产由 boot JacksonConfig 提供）；
 * advice 挂 GlobalExceptionHandler（生产 401 由 AuthInterceptor，本测试不装拦截器）。
 * String 转换器必须排在 Jackson 之前：SSE 帧的 "data:"/"\n\n" 字符串块若落到 Jackson
 * 会被序列化成带引号的 JSON 字符串，破坏 SSE 线格式。</p>
 */
class SessionControllerChatContractTest {
    private static final ObjectMapper SNAKE_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private SessionStore sessionStore;
    private MessageStore messageStore;
    private MemoryStore memoryStore;
    private McpClient mcpClient;
    private MemoryExtractor memoryExtractor;
    private ScriptedRuntime runtime;
    private MockMvc mockMvc;

    /**
     * 假 AgentRuntime：chat 按脚本函数出流，并记录最后一条 ChatCommand 与 dropAgent 目标
     */
    static class ScriptedRuntime implements AgentRuntime {
        Function<ChatCommand, Flux<AgentEvent>> script = cmd -> Flux.empty();
        ChatCommand lastCommand;
        String droppedSessionId;

        /**
         * chat.
         *
         * @param cmd cmd
         * @return result
         */
        @Override
        public Flux<AgentEvent> chat(ChatCommand cmd) {
            lastCommand = cmd;
            return script.apply(cmd);
        }

        /**
         * warmUp.
         */
        @Override
        public void warmUp() {
        }

        /**
         * reloadModel.
         */
        @Override
        public void reloadModel() {
        }

        /**
         * reloadMcps.
         */
        @Override
        public void reloadMcps() {
        }

        /**
         * dropAllAgents.
         */
        @Override
        public void dropAllAgents() {
        }

        /**
         * dropAgent.
         *
         * @param sessionId sessionId
         */
        @Override
        public void dropAgent(String sessionId) {
            droppedSessionId = sessionId;
        }
    }

    @BeforeEach
    void setUp() {
        sessionStore = mock(SessionStore.class);
        messageStore = mock(MessageStore.class);
        memoryStore = mock(MemoryStore.class);
        mcpClient = mock(McpClient.class);
        memoryExtractor = mock(MemoryExtractor.class);
        runtime = new ScriptedRuntime();
        SessionController controller = new SessionController(
                sessionStore, messageStore, memoryStore, runtime, mcpClient, memoryExtractor,
                new WealthpilotProperties());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(
                        new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter(SNAKE_MAPPER))
                .build();
    }

    // ---------- fixtures ----------

    private Session activeSession() {
        Session session = new Session();
        session.setId("sess_1");
        session.setCustomerId(3);
        session.setTitle("新会话");
        session.setStatus("active");
        session.setCreatedAt("2026-09-08T00:00:00Z");
        session.setUpdatedAt("2026-09-08T00:00:01Z");
        return session;
    }

    /**
     * Python _load_customer/_validate_customer_exists：customer_detail 完整包（内层 customer 带 CUST_NAME）
     */
    private void stubCustomerExists() {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("CUST_NAME", "客户A");
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("customer", inner);
        full.put("assetInfo", Map.of("total", 100));
        when(mcpClient.getCustomerFull(3)).thenReturn(Mono.just(full));
    }

    private static TextEvent text(String value) {
        TextEvent event = new TextEvent();
        event.setType("text");
        event.setText(value);
        return event;
    }

    private static ReasoningEvent reasoning(String value) {
        ReasoningEvent event = new ReasoningEvent();
        event.setType("reasoning");
        event.setText(value);
        return event;
    }

    private static FinalEvent finalEvent(String content) {
        FinalEvent event = new FinalEvent();
        event.setType("final");
        event.setContent(content);
        return event;
    }

    private static ToolCallEvent toolStart(String name, Map<String, Object> args) {
        ToolCallEvent event = new ToolCallEvent();
        event.setType("tool_call");
        event.setPhase("start");
        event.setName(name);
        event.setArgs(args);
        return event;
    }

    private MvcResult chatPerform(String message) throws Exception {
        return mockMvc.perform(post("/api/sessions/sess_1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"" + message + "\"}"))
                .andReturn();
    }

    // ---------- chat：前置校验分支 ----------

    @Test
    void chat_sessionMissing_404() throws Exception {
        when(sessionStore.getSession("sess_x")).thenReturn(null);

        MockHttpServletResponse response = mockMvc.perform(post("/api/sessions/sess_x/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\"}"))
                .andExpect(status().isNotFound())
                .andReturn().getResponse();

        assertThat(detail(response)).isEqualTo("会话不存在");
        assertThat(runtime.lastCommand).isNull();
        verify(messageStore, never()).addMessage(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void chat_archivedSession_409() throws Exception {
        Session archived = activeSession();
        archived.setStatus("archived");
        when(sessionStore.getSession("sess_1")).thenReturn(archived);

        MockHttpServletResponse response = chatPerform("你好").getResponse();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(detail(response)).isEqualTo("会话已归档");
        verify(messageStore, never()).addMessage(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void chat_customerMissing_404_andNoUserMessageStored() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        when(mcpClient.getCustomerFull(3)).thenReturn(Mono.empty());

        MockHttpServletResponse response = chatPerform("你好").getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(detail(response)).isEqualTo("客户不存在");

        // Python：_load_customer 在 store.add_message("user",...) 之前 → 客户缺失时 user 消息不落库
        verify(messageStore, never()).addMessage(anyString(), anyString(), anyString(), any(), any());
        assertThat(runtime.lastCommand).isNull();
    }

    @Test
    void chat_okTrueWithEmptyData_passes_withQuestionMarkCustomerName() throws Exception {
        // Python _load_customer 仅判 `is None`：MCP ok=true+data:{}（unwrapEnvelope 返回空 Map 非 null）
        // 必须放行，customerName 回落 "?"（get_pair：无 CUST_NAME/name → "?"）；误判 isEmpty→404 即回归
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        when(mcpClient.getCustomerFull(3)).thenReturn(Mono.just(new LinkedHashMap<>()));
        runtime.script = cmd -> Flux.just(text("你好"));

        MockHttpServletResponse response = finishAsync(chatPerform("在吗")).getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(runtime.lastCommand).isEqualTo(new ChatCommand("sess_1", 3, "?", "在吗"));
        verify(messageStore).addMessage("sess_1", "user", "在吗", null, null);
    }

    @Test
    void listSessionsAndMemory_okTrueWithEmptyData_passAs200() throws Exception {
        // Python _validate_customer_exists 仅判 `is None`：空 data Map 放行 → sessions/memory 均 200
        when(mcpClient.getCustomerFull(7)).thenReturn(Mono.just(new LinkedHashMap<>()));
        when(sessionStore.listSessions(7, false)).thenReturn(List.of());
        when(memoryStore.recent(7, 50)).thenReturn(List.of());

        MockHttpServletResponse sessions = mockMvc.perform(get("/api/customers/7/sessions"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(SNAKE_MAPPER.readValue(sessions.getContentAsString(StandardCharsets.UTF_8), LIST_MAP_TYPE))
                .isEmpty();

        MockHttpServletResponse memory = mockMvc.perform(get("/api/customers/7/memory"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(SNAKE_MAPPER.readValue(memory.getContentAsString(StandardCharsets.UTF_8), LIST_MAP_TYPE))
                .isEmpty();
    }

    @Test
    void chat_blankMessage_400() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());

        mockMvc.perform(post("/api/sessions/sess_1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"  \"}"))
                .andExpect(status().isBadRequest());

        verify(messageStore, never()).addMessage(anyString(), anyString(), anyString(), any(), any());
        assertThat(runtime.lastCommand).isNull();
    }

    @Test
    void chat_messageOver8000_400() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());

        mockMvc.perform(post("/api/sessions/sess_1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"" + "长".repeat(8001) + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chat_executorRejected_503_serviceBusy() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        stubCustomerExists();

        // reactor 实证：subscribeOn 调度拒绝经 onError 同步送达（ReactorRejectedExecutionException
        // 本身即 RejectedExecutionException）——controller 须在返回 emitter 前转 503 JSON
        runtime.script = cmd -> Flux.error(Exceptions.failWithRejected("Scheduler unavailable"));

        MockHttpServletResponse response = chatPerform("你好").getResponse();

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(detail(response)).isEqualTo("服务繁忙");

        // user 消息已落库（发生在泵送之前，与 Python 顺序一致）；assistant 不落库、记忆不提取
        verify(messageStore).addMessage("sess_1", "user", "你好", null, null);
        verify(messageStore, never()).addMessage(eq("sess_1"), eq("assistant"), anyString(), anyString(), any());
        verify(memoryExtractor, never()).maybeExtract(anyInt(), anyString());
    }

    // ---------- chat：正常流 ----------

    @Test
    void chat_happyPath_finalOverridesText_doneFrame_persistsAndExtractsMemory() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        stubCustomerExists();
        runtime.script = cmd -> Flux.just(
                reasoning("思考"), reasoning("中"),
                text("你"), text("好"),
                toolStart("wealth_assistant_customer_detail", Map.of("customerId", 3)),
                finalEvent("最终答案"));

        MvcResult result = chatPerform("你好吗");
        assertThat(result.getResponse().getStatus()).isEqualTo(200);

        // Python StreamingResponse headers（sessions.py:153）：no-cache + 关 nginx 缓冲 + SSE 媒体类型；
        // 前端逐帧打字机效果依赖 no-buffering（头误删 → nginx 整段缓冲白屏，必须测试可见）
        assertThat(result.getResponse().getHeader("Cache-Control")).isEqualTo("no-cache");
        assertThat(result.getResponse().getHeader("X-Accel-Buffering")).isEqualTo("no");
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
        result = finishAsync(result);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);

        // data-only 帧（无 event: 行），顺序与脚本一致，done 收尾
        List<Map<String, Object>> frames = parseFrames(body);
        assertThat(body).doesNotContain("event:");
        assertThat(frames).hasSize(7);
        assertThat(frames.get(0)).isEqualTo(Map.of("type", "reasoning", "text", "思考"));
        assertThat(frames.get(1)).isEqualTo(Map.of("type", "reasoning", "text", "中"));
        assertThat(frames.get(2)).isEqualTo(Map.of("type", "text", "text", "你"));
        assertThat(frames.get(3)).isEqualTo(Map.of("type", "text", "text", "好"));
        Map<String, Object> toolFrame = frames.get(4);
        assertThat(toolFrame.get("type")).isEqualTo("tool_call");
        assertThat(asMap(toolFrame.get("tool"))).containsEntry("phase", "start")
                .containsEntry("name", "wealth_assistant_customer_detail")
                .containsEntry("args", Map.of("customerId", 3));
        assertThat(frames.get(5)).isEqualTo(Map.of("type", "final", "content", "最终答案"));
        assertThat(frames.get(6)).isEqualTo(Map.of("type", "done"));

        // user 先落库，assistant 后落库（InOrder）
        InOrder order = inOrder(messageStore);
        order.verify(messageStore).addMessage("sess_1", "user", "你好吗", null, null);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> toolCalls = ArgumentCaptor.forClass(List.class);
        order.verify(messageStore).addMessage(eq("sess_1"), eq("assistant"),
                eq("最终答案"),          // final 覆盖 text 拼接
                eq("思考中"),            // reasoning 拼接
                toolCalls.capture());

        // tool_calls 数组：元素 == 已发帧的 tool 内层（Python 同款）
        assertThat(toolCalls.getValue()).hasSize(1);
        assertThat(toolCalls.getValue().get(0)).isEqualTo(asMap(toolFrame.get("tool")));

        // memory 提取触发（content = final 覆盖后的正文）
        verify(memoryExtractor).maybeExtract(3, "最终答案");

        // ChatCommand：customerId 由 session 解析、customerName 走 _normalize_customer+CUST_NAME
        assertThat(runtime.lastCommand).isEqualTo(new ChatCommand("sess_1", 3, "客户A", "你好吗"));
    }

    @Test
    void chat_noFinal_contentIsJoinedText() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        stubCustomerExists();
        runtime.script = cmd -> Flux.just(text("你好"), text("，世界"));

        MvcResult result = finishAsync(chatPerform("hi"));

        List<Map<String, Object>> frames = parseFrames(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(frames.get(frames.size() - 1)).isEqualTo(Map.of("type", "done"));

        // Python: content = "".join(text_parts)
        verify(messageStore).addMessage(eq("sess_1"), eq("assistant"), eq("你好，世界"), eq(""), any());
        verify(memoryExtractor).maybeExtract(3, "你好，世界");
    }

    @Test
    void chat_streamError_errorFrameThenDoneAndStillPersists() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        stubCustomerExists();
        runtime.script = cmd -> Flux.concat(
                Flux.just(text("部分")), Flux.error(new RuntimeException("网关炸了")));

        MvcResult result = chatPerform("hi");

        // 绝不 completeWithError：HTTP 层仍是 200 SSE，错误经 error 帧表达
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        result = finishAsync(result);

        List<Map<String, Object>> frames = parseFrames(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(frames).containsExactly(
                Map.of("type", "text", "text", "部分"),
                Map.of("type", "error", "error", "网关炸了"),
                Map.of("type", "done")); // error 帧后仍 done 收尾

        // Python except 分支：错误帧后仍落库（content=已流出的 text 拼接）+ 记忆提取
        verify(messageStore).addMessage(eq("sess_1"), eq("assistant"), eq("部分"), eq(""), any());
        verify(memoryExtractor).maybeExtract(3, "部分");
    }

    // ---------- 其余契约端点 ----------

    @Test
    void listSessions_bareArray_snakeCase_andCustomer404() throws Exception {
        stubCustomerExists();
        when(sessionStore.listSessions(3, false)).thenReturn(List.of(activeSession()));

        MockHttpServletResponse response = mockMvc.perform(get("/api/customers/3/sessions"))
                .andExpect(status().isOk())
                .andReturn().getResponse();

        List<Map<String, Object>> body = SNAKE_MAPPER.readValue(
                response.getContentAsString(StandardCharsets.UTF_8), LIST_MAP_TYPE);
        assertThat(body).hasSize(1);
        assertThat(body.get(0)).containsEntry("id", "sess_1")
                .containsEntry("customer_id", 3)
                .containsEntry("title", "新会话")
                .containsEntry("status", "active")
                .containsEntry("created_at", "2026-09-08T00:00:00Z")
                .containsEntry("updated_at", "2026-09-08T00:00:01Z");

        // include_archived=true 透传
        mockMvc.perform(get("/api/customers/3/sessions?include_archived=true")).andExpect(status().isOk());
        verify(sessionStore).listSessions(3, true);

        // 客户不存在 → 404（Python _validate_customer_exists）
        when(mcpClient.getCustomerFull(99)).thenReturn(Mono.empty());
        mockMvc.perform(get("/api/customers/99/sessions")).andExpect(status().isNotFound());
    }

    @Test
    void createSession_201_bareObject() throws Exception {
        stubCustomerExists();
        when(sessionStore.createSession(3, "新会话")).thenReturn(activeSession());

        MockHttpServletResponse response = mockMvc.perform(post("/api/customers/3/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"新会话\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();

        Map<String, Object> body = SNAKE_MAPPER.readValue(
                response.getContentAsString(StandardCharsets.UTF_8), MAP_TYPE);
        assertThat(body).containsEntry("id", "sess_1").containsEntry("customer_id", 3);
    }

    @Test
    void patchSession_dtoOr404() throws Exception {
        Session patched = activeSession();
        patched.setStatus("archived");
        when(sessionStore.updateSession("sess_1", null, "archived")).thenReturn(Optional.of(patched));

        MockHttpServletResponse response = mockMvc.perform(patch("/api/sessions/sess_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"archived\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(SNAKE_MAPPER.readValue(response.getContentAsString(StandardCharsets.UTF_8), MAP_TYPE))
                .containsEntry("status", "archived");

        when(sessionStore.updateSession("sess_x", null, "archived")).thenReturn(Optional.empty());
        mockMvc.perform(patch("/api/sessions/sess_x")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"archived\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void deleteSession_204_dropsAgent_or404() throws Exception {
        when(sessionStore.deleteSession("sess_1")).thenReturn(true);

        mockMvc.perform(delete("/api/sessions/sess_1"))
                .andExpect(status().isNoContent());
        assertThat(runtime.droppedSessionId).isEqualTo("sess_1"); // Python: runtime.drop_agent(session_id)

        when(sessionStore.deleteSession("sess_x")).thenReturn(false);
        mockMvc.perform(delete("/api/sessions/sess_x"))
                .andExpect(status().isNotFound());
    }

    @Test
    void messages_bareArray_toolCallsAlwaysArray() throws Exception {
        when(sessionStore.getSession("sess_1")).thenReturn(activeSession());
        Message good = message("msg_1", "assistant", "[{\"phase\":\"start\",\"name\":\"t\",\"args\":{\"customerId\":3}}]");
        Message bad = message("msg_2", "assistant", "not-json");
        Message user = message("msg_0", "user", null);
        when(messageStore.listMessages("sess_1")).thenReturn(List.of(user, good, bad));

        MockHttpServletResponse response = mockMvc.perform(get("/api/sessions/sess_1/messages"))
                .andExpect(status().isOk())
                .andReturn().getResponse();

        List<Map<String, Object>> body = SNAKE_MAPPER.readValue(
                response.getContentAsString(StandardCharsets.UTF_8), LIST_MAP_TYPE);
        assertThat(body).hasSize(3);
        assertThat(body.get(0)).containsEntry("id", "msg_0").containsEntry("session_id", "sess_1")
                .containsEntry("role", "user").containsEntry("tool_calls", List.of());
        assertThat(body.get(1).get("tool_calls")).isEqualTo(List.of(
                Map.of("phase", "start", "name", "t", "args", Map.of("customerId", 3))));

        // 契约：坏 JSON → 空数组（绝不 null/字符串）
        assertThat(body.get(2).get("tool_calls")).isEqualTo(List.of());

        // session 404 校验（两个 messages 端点同语义）
        when(sessionStore.getSession("sess_x")).thenReturn(null);
        mockMvc.perform(get("/api/sessions/sess_x/messages")).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/customers/3/sessions/sess_x/messages")).andExpect(status().isNotFound());
    }

    @Test
    void memory_customer404_thenBareArrayOldestFirst() throws Exception {
        // 客户不存在 → 404 客户不存在（先验客户再查记忆，Python customer_memory）
        when(mcpClient.getCustomerFull(99)).thenReturn(Mono.empty());
        mockMvc.perform(get("/api/customers/99/memory")).andExpect(status().isNotFound());

        stubCustomerExists();
        CustomerMemory older = memory("mem_1", "insight", "旧记忆");
        CustomerMemory newer = memory("mem_2", "preference", "新记忆");

        // MemoryStore.recent 返回 created_at 倒序 [新, 旧]；端点须 [::-1] 反转成升序（Python list_memory）
        when(memoryStore.recent(3, 50)).thenReturn(List.of(newer, older));

        MockHttpServletResponse response = mockMvc.perform(get("/api/customers/3/memory"))
                .andExpect(status().isOk())
                .andReturn().getResponse();

        List<Map<String, Object>> body = SNAKE_MAPPER.readValue(
                response.getContentAsString(StandardCharsets.UTF_8), LIST_MAP_TYPE);
        assertThat(body).hasSize(2);
        assertThat(body.get(0)).containsEntry("id", "mem_1").containsEntry("customer_id", 3)
                .containsEntry("kind", "insight").containsEntry("content", "旧记忆")
                .containsEntry("created_at", "2026-09-08T00:00:00Z");
        assertThat(body.get(1)).containsEntry("id", "mem_2").containsEntry("kind", "preference");
    }

    @Test
    void nonContractEndpointsRemoved_404() throws Exception {
        // 已删除的非契约端点：GET /api/sessions（Map 包装版）、POST /api/sessions（customer_id query 版）
        mockMvc.perform(get("/api/sessions")).andExpect(status().isNotFound());
        mockMvc.perform(post("/api/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"x\"}"))
                .andExpect(status().isNotFound());
    }

    // ---------- helpers ----------

    private Message message(String id, String role, String toolCallsJson) {
        Message message = new Message();
        message.setId(id);
        message.setSessionId("sess_1");
        message.setRole(role);
        message.setContent("内容");
        message.setReasoning("");
        message.setToolCalls(toolCallsJson == null ? "[]" : toolCallsJson);
        message.setCreatedAt("2026-09-08T00:00:00Z");
        return message;
    }

    private CustomerMemory memory(String id, String kind, String content) {
        CustomerMemory memory = new CustomerMemory();
        memory.setId(id);
        memory.setCustomerId(3);
        memory.setKind(kind);
        memory.setContent(content);
        memory.setCreatedAt("2026-09-08T00:00:00Z");
        return memory;
    }

    /**
     * 同步脚本流下 emitter 在 handler 返回前已 complete，帧已写入响应，无需 asyncDispatch
     * （Spring 自家 SseEmitter 测试同样直接读响应）；仅当响应仍为空时等待异步收尾兜底。
     *
     * @param result result
     * @return result
     * @throws Exception when error
     */
    private MvcResult finishAsync(MvcResult result) throws Exception {
        if (result.getRequest().isAsyncStarted() && result.getResponse().getContentAsByteArray().length == 0) {
            long deadline = System.currentTimeMillis() + 5000L;
            while (result.getResponse().getContentAsByteArray().length == 0
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
        }
        return result;
    }

    private String detail(MockHttpServletResponse response) throws Exception {
        return String.valueOf(SNAKE_MAPPER.readValue(
                response.getContentAsString(StandardCharsets.UTF_8), MAP_TYPE).get("detail"));
    }

    private List<Map<String, Object>> parseFrames(String body) throws Exception {
        List<Map<String, Object>> frames = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (line.startsWith("data:")) {
                frames.add(SNAKE_MAPPER.readValue(line.substring("data:".length()).trim(), MAP_TYPE));
            }
        }
        return frames;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
