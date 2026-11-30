/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.ReasoningEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import com.wealthpilot.agent.ping.ModelPingService;
import com.wealthpilot.agent.spi.AgentRuntime;
import com.wealthpilot.api.advice.GlobalExceptionHandler;
import com.wealthpilot.common.config.WealthpilotProperties;import com.wealthpilot.api.controller.CustomerController;
import com.wealthpilot.api.controller.SessionController;
import com.wealthpilot.api.controller.admin.McpAdminController;
import com.wealthpilot.api.controller.admin.ModelAdminController;
import com.wealthpilot.api.controller.admin.SkillAdminController;
import com.wealthpilot.domain.entity.McpServer;
import com.wealthpilot.domain.entity.Message;
import com.wealthpilot.domain.entity.ModelConfig;
import com.wealthpilot.domain.entity.Session;
import com.wealthpilot.domain.service.MemoryExtractor;
import com.wealthpilot.domain.skill.FileSkillStore;
import com.wealthpilot.domain.skill.SkillRecord;
import com.wealthpilot.domain.skill.SkillZipService;
import com.wealthpilot.domain.store.MemoryStore;
import com.wealthpilot.domain.store.MessageStore;
import com.wealthpilot.domain.store.McpServerAdminStore;
import com.wealthpilot.domain.store.ModelAdminStore;
import com.wealthpilot.domain.store.SessionStore;
import com.wealthpilot.mcp.McpClient;
import com.wealthpilot.mcp.transport.McpToolCaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 契约快照回归基线（实施计划 Phase 6 / 风险 (h)）：用 MockMvc 跑关键端点，把响应 JSON 落盘到
 * 仓库根 {@code docs/contract-snapshots/*.json}，作为前端/Python drop-in 契约的黄金基线。
 *
 * <p><b>为什么需要</b>：透传响应（summary/customers 列表/SSE 帧）一律 LinkedHashMap，命名策略不改
 * Map key；一旦有人把 Map 改成 POJO、误启 Jackson NON_NULL（吞掉 null 键）、或改键名，全局 SNAKE_CASE
 * 不会报错但契约会静默漂移。本测试对每个端点做<b>键级结构</b>断言（递归比较键集合 + 值类型 +
 * 数组元素结构），漂移即失败。</p>
 *
 * <p><b>覆盖端点</b>：customers 列表 / customer summary / session 列表 / message 列表 /
 * admin model 行 / admin mcp 行 / admin skill 列表 / chat SSE 帧序。</p>
 *
 * <p><b>两种模式</b>：</p>
 * <ul>
 * <li>快照文件不存在 → 自动落盘当前响应（首跑建立基线）。</li>
 * <li>快照文件已存在 → 比较键级结构；不比较字面值（时间戳/计数等数据相关值允许变化）。</li>
 * </ul>
 *
 * <p><b>再生成基线命令</b>（改动契约后有意更新快照时）：</p>
 * <pre>
 * mvn -pl wealthpilot-api test -Dtest=ContractSnapshotTest -Dcontract.snapshots.regenerate=true
 * </pre>
 * 也可用 {@code -Dcontract.snapshots.dir=/abs/path} 覆盖落盘目录（默认仓库根 docs/contract-snapshots）。
 *
 * <p>装配复刻各控制器契约测试：standaloneSetup + SNAKE_CASE mapper（生产由 boot JacksonConfig 提供）
 * + GlobalExceptionHandler；StringHttpMessageConverter 必须排在 Jackson 前（SSE data-only 帧线格式）。
 * 依赖全部 Mockito 打桩为确定性 fixture，故响应字节稳定，可安全落盘为基线。</p>
 */
class ContractSnapshotTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();

    /**
     * 再生成开关：-Dcontract.snapshots.regenerate=true 时无条件覆盖快照文件
     */
    private static final boolean REGENERATE = Boolean.getBoolean("contract.snapshots.regenerate");

    private McpClient mcpClient;
    private SessionStore sessionStore;
    private MessageStore messageStore;
    private MemoryStore memoryStore;
    private ModelAdminStore modelAdminStore;
    private McpServerAdminStore mcpServerAdminStore;
    private FileSkillStore fileSkillStore;
    private AgentRuntime agentRuntime;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mcpClient = mock(McpClient.class);
        sessionStore = mock(SessionStore.class);
        messageStore = mock(MessageStore.class);
        memoryStore = mock(MemoryStore.class);
        modelAdminStore = mock(ModelAdminStore.class);
        mcpServerAdminStore = mock(McpServerAdminStore.class);
        fileSkillStore = mock(FileSkillStore.class);
        agentRuntime = mock(AgentRuntime.class);
        ModelPingService pingService = mock(ModelPingService.class);
        McpToolCaller mcpToolCaller = mock(McpToolCaller.class);
        SkillZipService skillZipService = mock(SkillZipService.class);
        MemoryExtractor memoryExtractor = mock(MemoryExtractor.class);

        CustomerController customerController = new CustomerController(mcpClient);
        SessionController sessionController = new SessionController(
                sessionStore, messageStore, memoryStore, agentRuntime, mcpClient, memoryExtractor,
                new WealthpilotProperties());
        ModelAdminController modelAdminController = new ModelAdminController(
                modelAdminStore, pingService, agentRuntime);
        McpAdminController mcpAdminController = new McpAdminController(
                mcpServerAdminStore, mcpToolCaller, agentRuntime);
        SkillAdminController skillAdminController = new SkillAdminController(
                fileSkillStore, skillZipService, agentRuntime);

        mockMvc = MockMvcBuilders
                .standaloneSetup(customerController, sessionController,
                        modelAdminController, mcpAdminController, skillAdminController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(
                        new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter(MAPPER))
                .build();

        stubFixtures();
    }

    /**
     * 所有端点共用的确定性桩数据（值稳定，便于落盘为黄金基线）。
     */
    private void stubFixtures() {
        // customers 列表（透传 MCP data 段，键名原样：CUST_NAME 大写不受命名策略影响）
        when(mcpClient.listCustomers(null, 1, 50)).thenReturn(Mono.just(pairMap(List.of(
                "customers", List.of(
                        pairMap(List.of("id", 1, "CUST_NAME", "客户A", "CUST_LVL_CD", "03", "risk_rating", "R2")),
                        pairMap(List.of("id", 2, "CUST_NAME", "客户B", "CUST_LVL_CD", "05", "risk_rating", "R3"))),
                "total", 2))));

        // customer 完整画像（summary 与 validateCustomerExists 共用同一桩）
        when(mcpClient.getCustomerFull(3)).thenReturn(Mono.just(customerFull()));

        // sessions 列表
        when(sessionStore.listSessions(3, false)).thenReturn(List.of(session("sess_1"), session("sess_2")));

        // 单会话（messages / chat 前置校验）
        when(sessionStore.getSession("sess_1")).thenReturn(session("sess_1"));

        // messages 列表：user（无 tool_calls）+ assistant（带 tool_calls），覆盖数组元素并集结构
        when(messageStore.listMessages("sess_1")).thenReturn(List.of(
                message("msg_0", "user", "[]"),
                message("msg_1", "assistant",
                        "[{\"phase\":\"start\",\"name\":\"wealth_assistant_customer_detail\",\"args\":{\"customerId\":3}},"
                                + "{\"phase\":\"end\",\"name\":\"wealth_assistant_customer_detail\",\"preview\":\"客户A 的持仓\"}]")));

        // admin model 行（token 永不明文：只回打码 + token_set）
        when(modelAdminStore.listModels()).thenReturn(List.of(
                model(1, "主对话模型", "main", "__YOUR_API_KEY__"),
                model(2, "初印象模型", "impression", "")));

        // admin mcp 行
        when(mcpServerAdminStore.listMcpServers()).thenReturn(List.of(
                mcpServer(1, "wealth-assistant-customer", "http://localhost:3101/mcp", ""),
                mcpServer(2, "wealth-assistant-product", "http://localhost:3102/mcp", "tok")));

        // admin skill 列表
        when(fileSkillStore.list()).thenReturn(List.of(
                new SkillRecord("客户初印象", "生成客户初印象", Path.of("skills", "customer-impression"), 1_700_000_000L),
                new SkillRecord("持仓诊断", "诊断客户持仓结构", Path.of("skills", "holding-diagnosis"), 1_700_000_100L)));

        // chat SSE 帧序：reasoning → text×2 → tool_call(start) → tool_call(end) → final → done
        when(agentRuntime.chat(any())).thenReturn(Flux.just(
                reasoning("分析客户持仓结构"),
                text("您好"),
                text("，客户A"),
                toolStart("wealth_assistant_customer_detail", pairMap(List.of("customerId", 3))),
                toolEnd("wealth_assistant_customer_detail", "客户A 的持仓概览"),
                finalEvent("客户A当前持仓以固收类为主，建议关注 R2 级产品。")));
    }

    @Test
    void customersList() throws Exception {
        snapshot("customers-list", performJson(get("/api/customers")));
    }

    @Test
    void customerSummary() throws Exception {
        snapshot("customer-summary", performJson(get("/api/customers/3/summary")));
    }

    @Test
    void sessionsList() throws Exception {
        snapshot("sessions-list", performJson(get("/api/customers/3/sessions")));
    }

    @Test
    void messagesList() throws Exception {
        snapshot("messages-list", performJson(get("/api/sessions/sess_1/messages")));
    }

    @Test
    void adminModelRows() throws Exception {
        snapshot("admin-model-list", performJson(get("/api/admin/model")));
    }

    @Test
    void adminMcpRows() throws Exception {
        snapshot("admin-mcp-list", performJson(get("/api/admin/mcp")));
    }

    @Test
    void adminSkillsList() throws Exception {
        snapshot("admin-skills-list", performJson(get("/api/admin/skills")));
    }

    @Test
    void chatSseFrames() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/sessions/sess_1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"帮我看看持仓\"}"))
                .andExpect(status().isOk())
                .andReturn();
        result = finishAsync(result);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);

        // data-only 线格式：绝无 event: 行（前端只解析 data: 行）
        assertThat(body).doesNotContain("event:");
        ArrayNode frames = MAPPER.createArrayNode();
        for (Map<String, Object> frame : parseFrames(body)) {
            frames.add(MAPPER.valueToTree(frame));
        }

        // 帧序末尾必须是 done
        assertThat(frames.get(frames.size() - 1).get("type").asText()).isEqualTo("done");
        snapshot("chat-sse-frames", frames);
    }

    // ---------- 快照落盘 / 键级结构比较 ----------

    /**
     * 落盘当前响应为基线（不存在或 REGENERATE）；否则比较键级结构，漂移即失败。
     *
     * @param name name
     * @param actual actual
     * @throws Exception when error
     */
    private void snapshot(String name, JsonNode actual) throws Exception {
        Path file = snapshotDir().resolve(name + ".json");
        String actualJson = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(actual);
        if (REGENERATE || !Files.exists(file)) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, actualJson + System.lineSeparator(), StandardCharsets.UTF_8);
            return; // 基线已记录（首跑或显式再生成）
        }
        JsonNode saved = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        assertThat(shape(actual))
                .as("契约快照 [%s] 键级结构漂移（键名/键集/值类型/数组元素结构变化）。"
                        + "若为有意变更，请再生成基线："
                        + "mvn -pl wealthpilot-api test -Dtest=ContractSnapshotTest "
                        + "-Dcontract.snapshots.regenerate=true", name)
                .isEqualTo(shape(saved));
    }

    /**
     * 解析仓库根 docs/contract-snapshots（从模块 user.dir 向上找含 docs 的目录 = 仓库根）。
     *
     * @return result
     */
    private static Path snapshotDir() {
        String override = System.getProperty("contract.snapshots.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("docs"))) {
                return p.resolve("docs").resolve("contract-snapshots");
            }
        }
        return dir.getParent().resolve("docs").resolve("contract-snapshots");
    }

    /**
     * 键级结构签名：对象=排序键集递归、数组=元素结构并集、标量=类型名（string/number/boolean/null）。
     * 只编码结构与类型，不含字面值——数据相关值（计数/时间戳/打码串）可自由变化而不触发失败，
     * 但键被改名/增删（含 NON_NULL 吞 null 键）或值类型改变会使签名变化。
     *
     * @param node node
     * @return result
     */
    private static String shape(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        appendShape(node, sb);
        return sb.toString();
    }

    private static void appendShape(JsonNode node, StringBuilder sb) {
        if (node == null || node.isNull()) {
            sb.append("null");
        } else if (node.isObject()) {
            List<String> keys = new ArrayList<>();
            node.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys);
            sb.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(keys.get(i)).append(':');
                appendShape(node.get(keys.get(i)), sb);
            }
            sb.append('}');
        } else if (node instanceof ArrayNode arrayNode) {
            if (arrayNode.isEmpty()) {
                sb.append("[]");
            } else {
                sb.append('[');
                appendShape(mergeElements(arrayNode), sb);
                sb.append(']');
            }
        } else if (node.isNumber()) {
            sb.append("number");
        } else if (node.isBoolean()) {
            sb.append("boolean");
        } else if (node.isTextual()) {
            sb.append("string");
        } else {
            sb.append(node.getNodeType());
        }
    }

    /**
     * 数组所有元素折叠成一个代表性节点（对象键并集），使异构数组（如 tool_calls）结构完整入签名。
     *
     * @param arr arr
     * @return result
     */
    private static JsonNode mergeElements(ArrayNode arr) {
        JsonNode acc = arr.get(0);
        for (int i = 1; i < arr.size(); i++) {
            acc = mergeNodes(acc, arr.get(i));
        }
        return acc;
    }

    private static JsonNode mergeNodes(JsonNode a, JsonNode b) {
        if (a.isObject() && b.isObject()) {
            ObjectNode merged = MAPPER.createObjectNode();
            Set<String> keys = new TreeSet<>();
            a.fieldNames().forEachRemaining(keys::add);
            b.fieldNames().forEachRemaining(keys::add);
            for (String k : keys) {
                JsonNode av = a.get(k);
                JsonNode bv = b.get(k);
                if (av == null) {
                    merged.set(k, bv);
                } else if (bv == null) {
                    merged.set(k, av);
                } else {
                    merged.set(k, mergeNodes(av, bv));
                }
            }
            return merged;
        }
        if (a.isArray() && b.isArray()) {
            ArrayNode merged = MAPPER.createArrayNode();
            JsonNode ea = a.isEmpty() ? null : a.get(0);
            JsonNode eb = b.isEmpty() ? null : b.get(0);
            if (ea != null && eb != null) {
                merged.add(mergeNodes(ea, eb));
            } else if (ea != null) {
                merged.add(ea);
            } else if (eb != null) {
                merged.add(eb);
            }
            return merged;
        }
        return a; // 标量或类型不一致：保留 a，类型差异由 appendShape 各自编码
    }

    // ---------- MockMvc / SSE helpers ----------

    private JsonNode performJson(org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
        MvcResult result = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private List<Map<String, Object>> parseFrames(String body) throws Exception {
        List<Map<String, Object>> frames = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (line.startsWith("data:")) {
                frames.add(MAPPER.readValue(line.substring("data:".length()).trim(),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                        }));
            }
        }
        return frames;
    }

    /**
     * 同步脚本流下 emitter 在 handler 返回前已 complete；仅响应仍空时等待异步收尾兜底。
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

    // ---------- fixtures ----------

    /**
     * kv 键值对列表（偶数个元素：k1, v1, k2, v2...）→ LinkedHashMap（保持插入序）
     */
    private static Map<String, Object> pairMap(List<Object> kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.size(); i += 2) {
            m.put(String.valueOf(kv.get(i)), kv.get(i + 1));
        }
        return m;
    }

    private Map<String, Object> customerFull() {
        return pairMap(List.of(
                "customer", pairMap(List.of("CUST_NAME", "客户A", "CUST_LVL_CD", "03", "risk_rating", "R2")),
                "assetInfo", pairMap(List.of("total_assets", 1_000_000, "aum", 98765.43)),
                "activityInfo", pairMap(List.of("last_contact", "2026-08-01")),
                "heldProducts", List.of(
                        pairMap(List.of("prd_nm", "稳健增利", "BAL", 50000.5)),
                        pairMap(List.of("prd_nm", "固收 enhancement", "current_value", "30000"))),
                "recommendations", List.of(pairMap(List.of("prd_nm", "R2 优选", "score", 92))),
                "recommendedProducts", List.of(pairMap(List.of("prd_nm", "旧推荐"))),
                "maturedProducts", List.of(pairMap(List.of("prd_nm", "到期产品A", "DUE_AMT", 10000)))));
    }

    private static Session session(String id) {
        Session session = new Session();
        session.setId(id);
        session.setCustomerId(3);
        session.setTitle("新会话");
        session.setStatus("active");
        session.setCreatedAt("2026-09-08T00:00:00Z");
        session.setUpdatedAt("2026-09-08T00:00:01Z");
        return session;
    }

    private static Message message(String id, String role, String toolCallsJson) {
        Message message = new Message();
        message.setId(id);
        message.setSessionId("sess_1");
        message.setRole(role);
        message.setContent("内容");
        message.setReasoning(role.equals("assistant") ? "思考过程" : "");
        message.setToolCalls(toolCallsJson);
        message.setCreatedAt("2026-09-08T00:00:00Z");
        return message;
    }

    private static ModelConfig model(int id, String name, String role, String token) {
        ModelConfig config = new ModelConfig();
        config.setId(id);
        config.setName(name);
        config.setBaseUrl("https://gw.example.com/v3");
        config.setModel("glm-5.3");
        config.setToken(token);
        config.setRole(role);
        config.setThinkingBudget(2048);
        config.setMaxTokens(4096);
        config.setEnabled(true);
        config.setCreatedAt("2026-09-01T00:00:00Z");
        config.setUpdatedAt("2026-09-02T00:00:00Z");
        return config;
    }

    private static McpServer mcpServer(int id, String name, String url, String token) {
        McpServer server = new McpServer();
        server.setId(id);
        server.setName(name);
        server.setUrl(url);
        server.setEnabled(true);
        server.setApiToken(token);
        server.setCreatedAt("2026-09-01T00:00:00Z");
        server.setUpdatedAt("2026-09-02T00:00:00Z");
        return server;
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

    private static ToolCallEvent toolStart(String name, Object args) {
        ToolCallEvent event = new ToolCallEvent();
        event.setType("tool_call");
        event.setPhase("start");
        event.setName(name);
        event.setArgs(args);
        return event;
    }

    private static ToolCallEvent toolEnd(String name, String preview) {
        ToolCallEvent event = new ToolCallEvent();
        event.setType("tool_call");
        event.setPhase("end");
        event.setName(name);
        event.setPreview(preview);
        return event;
    }
}
