/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.spike;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Result;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.wealthpilot.agent.registry.ModelFactory;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.common.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 一次性探针公共设施（Phase 3 第 0 步 SDK 行为 spike，结论已固化至各实现注释）。
 *
 * <p>职责：读网关凭据（env 注入，严禁写进仓库）、构建 Model（复用 Phase 2 ModelFactory）、
 * 注册真实 MCP customer server（3101）、构建 DeepAgent、驱动一轮 stream 并把每个
 * chunk 描述成可打印文本（type/index/payload 键原样，token 不经过此处）。</p>
 */
final class SpikeSupport {
    /**
     * 单轮 stream 的墙钟预算（毫秒）——thinking 模型 + 工具调用一轮可达分钟级
     */
    static final long ROUND_BUDGET_MS = 300_000L;

    /**
     * 单轮 chunk 数上限（防泵死循环）
     */
    static final int MAX_CHUNKS = 2000;

    private static final Logger log = LoggerFactory.getLogger(SpikeSupport.class);

    private SpikeSupport() {
    }

    static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    /**
     * 网关凭据缺失时跳过（assumeTrue），绝不让探针在 CI 假失败
     */
    static void assumeGateway() {
        assumeTrue(System.getenv("WEALTHPILOT_LLM_BASE_URL") != null
                        && !System.getenv("WEALTHPILOT_LLM_BASE_URL").isBlank()
                        && System.getenv("WEALTHPILOT_LLM_TOKEN") != null
                        && !System.getenv("WEALTHPILOT_LLM_TOKEN").isBlank(),
                "未注入 WEALTHPILOT_LLM_BASE_URL / WEALTHPILOT_LLM_TOKEN，跳过");
    }

    static String maskedToken() {
        String t = System.getenv("WEALTHPILOT_LLM_TOKEN");
        return t == null || t.length() < 2 ? "??" : t.substring(0, 2) + "***";
    }

    /**
     * 主对话 Model（thinking 开，走 properties 默认模板；与 DeepAgentRuntime 未来接线一致）
     */
    static Model buildMainModel() {
        WealthpilotProperties props = new WealthpilotProperties();
        ModelFactory factory = new ModelFactory(props);
        return factory.build(
                env("WEALTHPILOT_LLM_BASE_URL", ""),
                System.getenv("WEALTHPILOT_LLM_TOKEN"),
                env("WEALTHPILOT_LLM_MODEL", props.getLlm().getModel()),
                props.getLlm().getThinkingBudget(),
                props.getLlm().getMaxTokens(),
                true);
    }

    /**
     * 真实 MCP customer server 配置（默认 3101，探针期间须已启动，health 见 README）
     */
    static McpServerConfig customerMcpConfig() {
        return McpServerConfig.builder()
                .serverId("spike-wealth-customer")
                .serverName("wealth-assistant-customer")
                .serverPath(env("SPIKE_MCP_CUSTOMER_URL", "http://127.0.0.1:3101/mcp"))
                .clientType("streamable-http")

                // SDK 0.1.15 两处规避（同 McpRegistry）：authHeaders 补 Accept（否则 FastMCP 406）；
                // params 注入 HTTP/1.1 客户端（默认 HTTP_2 的 h2c upgrade 会破坏 POST body）
                .authHeaders(Map.of("Accept", "application/json, text/event-stream"))
                .params(Map.of("_ojw_http_client", HTTP_1_1_CLIENT))
                .build();
    }

    /**
     * 探针专用共享 HTTP/1.1 客户端（SDK resolveHttpClient 从 params._ojw_http_client 读取）
     */
    private static final HttpClient HTTP_1_1_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /**
     * 注册进 Runner.resourceMgr()（静态单例，幂等；同 McpRegistry.ensureRegistered 语义）
     */
    static void registerMcp(McpServerConfig cfg) {
        if (Runner.resourceMgr().getMcpServerConfig(cfg.getServerId()) == null) {
            // 0.1.15：resourceMgr 是静态方法（0.1.14 是公有字段），addMcpServer 同步返回
            // List<Result>（0.1.14 是 future 单 Result）
            List<Result<String>> results = Runner.resourceMgr()
                    .addMcpServer(cfg, List.of("spike"), 30.0);
            for (Result<String> result : results) {
                if (result.isError()) {
                    throw new IllegalStateException("MCP 注册失败: " + result.getError());
                }
            }
        }
    }

    /**
     * 构建 DeepAgent（systemPrompt 简化版：只要求它按指令调用工具，够探针用）
     */
    static DeepAgent agent(Model model, String systemPrompt, List<Object> rails,
                           List<McpServerConfig> mcps, List<String> skillDirs, List<String> skills) {
        DeepAgentConfig.DeepAgentConfigBuilder b = DeepAgentConfig.builder()
                .model(model)
                .systemPrompt(systemPrompt)
                .mcps(mcps)
                .rails(rails)
                .maxIterations(8)

                // javap 实证（DeepAgent.streamInternal/invokeInternal，0.1.14）：
                // isEnableTaskLoop()==false（默认）时 stream()/invoke() 只会返回一个
                // 裸 {type:"deep_agent_result", agent_name, mode, workspace, inputs, input}
                // 信封，**完全不调用内层 ReActAgent（无模型调用）**；只有 task-loop 分支
                // 会经 executeCoreLoopRound→invokeInnerRoundStreaming→collectStreamToResult
                // →ReActAgent.stream 真跑模型并把内层 chunk 转发到外层 session。
                // Python SDK 0.1.15 的 _run_single_round_stream 无此问题（单轮也跑 ReAct）
                // ——Java 侧生产实现（Phase 3a）必须 enableTaskLoop(true)，已记入 deviations。
                .enableTaskLoop(true);
        if (skillDirs != null) {
            b.skillDirectories(skillDirs);
        }
        if (skills != null) {
            b.skills(skills);
        }
        return HarnessFactory.createDeepAgent(b.build());
    }

    /**
     * 驱动一轮 stream：每轮 new AgentSessionApi（Python runtime.stream_chat 同款语义，
     * 0.1.14 时代叫 DeepAgentSession），conversation_id / user_id 进 inputs。
     * 返回 chunk 描述列表；每个 chunk 同步打印。
     */
    static List<String> runRound(DeepAgent agent, String sessionId, String conversationId,
                                 String query, String tag) {
        AgentSessionApi session = new AgentSessionApi("wp_" + sessionId, Map.of(), agent.getCard());
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", query);
        inputs.put("conversation_id", conversationId);
        inputs.put("user_id", "customer-1");
        Iterator<Object> it = agent.stream(inputs, session, List.of(StreamMode.OUTPUT));
        List<String> chunks = new ArrayList<>();
        long deadline = System.currentTimeMillis() + ROUND_BUDGET_MS;
        while (it.hasNext() && chunks.size() < MAX_CHUNKS
                && System.currentTimeMillis() < deadline) {
            Object chunk = it.next();
            String desc = describe(chunk);
            chunks.add(desc);
            log.info("[SPIKE][{}] CHUNK {}: {}", tag, chunks.size(), truncate(desc, 1200));
        }
        log.info("[SPIKE][{}] ROUND END chunks={}", tag, chunks.size());
        return chunks;
    }

    /**
     * chunk → "type=... index=... payload={...}"（payload 键原样输出，不做命名转换）
     */
    static String describe(Object chunk) {
        if (chunk == null) {
            return "null";
        }
        if (chunk instanceof TraceSchema ts) {
            int index = (chunk instanceof OutputSchema os) ? os.getIndex() : -1;
            return "class=" + chunk.getClass().getSimpleName()
                    + " type=" + ts.getType()
                    + " index=" + index
                    + " payload=" + toJson(ts.getPayload());
        }
        if (chunk instanceof Map<?, ?> m) {
            return "class=Map map=" + truncate(toJson(m), 800);
        }
        return "class=" + chunk.getClass().getName() + " toString=" + truncate(String.valueOf(chunk), 400);
    }

    static String toJson(Object value) {
        try {
            return JsonUtils.writeValueAsString(value);
        } catch (RuntimeException e) {
            return "<unserializable:" + value + ">";
        }
    }

    /**
     * messages（List<BaseMessage>）→ 每行 role + content 摘要，供多轮记忆/系统提示词检查
     */
    static String describeMessages(Object messagesValue) {
        if (!(messagesValue instanceof List<?> list)) {
            return "<not-a-list:" + messagesValue + ">";
        }
        StringBuilder sb = new StringBuilder();
        for (Object o : list) {
            if (o instanceof BaseMessage msg) {
                sb.append("\n    - role=").append(msg.getRole())
                        .append(" class=").append(o.getClass().getSimpleName())
                        .append(" content=").append(truncate(String.valueOf(msg.getContent()), 300));
            } else {
                sb.append("\n    - <").append(o == null ? "null" : o.getClass().getName())
                        .append("> ").append(truncate(String.valueOf(o), 200));
            }
        }
        return sb.toString();
    }

    static String truncate(String s, int max) {
        if (s == null) {
            return "null";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...(共" + s.length() + "字符)";
    }
}
