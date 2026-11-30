/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.guardrailverify;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;
import com.openjiuwen.agents.toolguardrail.config.FileGuardConfig;
import com.openjiuwen.agents.toolguardrail.config.RuleConfig;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionAskInterruptMapper;
import com.openjiuwen.agents.toolguardrail.rail.AllowedToolsGateRail;
import com.openjiuwen.agents.toolguardrail.rail.GuardrailDecisionObserverRail;
import com.openjiuwen.agents.toolguardrail.rail.GuardrailPermissionRail;
import com.openjiuwen.agents.toolguardrail.rail.PermissionEngineEnricher;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient;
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
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.security.PermissionCheckResult;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.ToolPermissionHost;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 动态验证 Demo：Mock LLM + Mock 工具驱动真实 agent 循环，端到端验证工具安全护栏
 * （DFX-003 / DFX-004 / FEAT-040 测试计划的代表性场景）。
 *
 * <p>不依赖真实 LLM 与网络：脚本化 ModelClient 按关键词发工具调用；LocalFunction 充当
 * bash / read_file / write_file / transfer_money 工具。每项断言对齐测试计划矩阵编号。</p>
 *
 * <p>驱动方式与 agent-core 的 PermissionInterruptRailRunnerE2ETest 相同：ReActAgent +
 * Runner.runAgentStreaming。护栏 rail 链与 ToolGuardrail.install() 注册的完全一致
 * （AllowedToolsGateRail / GuardrailPermissionRail / GuardrailDecisionObserverRail），
 * 由本类按相同顺序手动注册——因为 install() 只接受 DeepAgent，而 DeepAgent 的
 * taskLoop 需要事件队列 runtime，在纯 Demo 环境中不可用。</p>
 *
 * @since 2026-09-14
 */
public final class GuardrailVerifyDemo {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailVerifyDemo.class);
    private static final String TEST_PROVIDER = "GuardrailVerifyMirror";
    private static final String DENIED_MARKER = "[PERMISSION_DENIED]";
    private static final AtomicBoolean FACTORY_REGISTERED = new AtomicBoolean(false);

    private static final List<GuardrailDecisionRecord> auditRecords =
            Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger BASH_CALLS = new AtomicInteger();
    private static final AtomicInteger MCP_EXEC_CALLS = new AtomicInteger();
    private static final AtomicInteger READ_CALLS = new AtomicInteger();
    private static final AtomicInteger WRITE_CALLS = new AtomicInteger();
    private static final AtomicInteger TRANSFER_CALLS = new AtomicInteger();

    private static final Set<String> toolNames = ConcurrentHashMap.newKeySet();
    private static final Set<String> sessionIds = ConcurrentHashMap.newKeySet();

    /** 最近一次回给 LLM 的工具结果文本（含护栏拒绝消息），由 Mock LLM 记录。 */
    private static final StringBuilder LAST_TOOL_RESULTS = new StringBuilder();

    private GuardrailVerifyDemo() {
    }

    public static void main(String[] args) throws Exception {
        ensureFactoryRegistered();
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        Runner.setConfig(RunnerConfig.DEFAULT);

        Results results = new Results();
        try {
            scenarioA1GateShortCircuit(results);
            scenarioA2GateAliasCollapse(results);
            scenarioB1RuleAllow(results);
            scenarioB2RuleDeny(results);
            scenarioB3WildcardFullMatch(results);
            scenarioB4AskInterrupt(results);
            scenarioC1FileGuardReadDeny(results);
            scenarioD1AuditChain(results);
            scenarioE1RailChainShape(results);
        } finally {
            cleanup();
        }
        results.printSummary();
        if (results.failed > 0) {
            throw new IllegalStateException("guardrail verify failed: FAIL=" + results.failed);
        }
    }

    // ---------- 场景 A1：白名单短路（DFX-004 P 组） ----------
    private static void scenarioA1GateShortCircuit(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("a1-gate-short-circuit", List.of("bash", "read_file"));

        String output = runAgent(agent, "请执行 TRANSFER 转账", uniqueSessionId("a1"));

        results.check("A1 白名单短路：transfer_money 被拒",
                output.contains(DENIED_MARKER) && TRANSFER_CALLS.get() == 0,
                "output=" + snippet(output) + " TRANSFER_CALLS=" + TRANSFER_CALLS.get());
        results.check("A1 审计记录含 SHORT_CIRCUIT_DENY",
                auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.SHORT_CIRCUIT_DENY
                        && "transfer_money".equals(r.getToolName())),
                "records=" + decisions());
    }

    // ---------- 场景 A2：shell 别名归一（DFX-004 P 组） ----------
    private static void scenarioA2GateAliasCollapse(Results results) {
        resetCounters();
        // 白名单只写 bash，不写 mcp_exec_command —— mcp_exec_command 是 shell 别名，
        // 归一化后视同 bash。gate 不应短路拒绝；defaults=ask 下进入 ASK 中断
        // （中断提示应显示归一化后的 bash）。另用 cat 规则（allow）验证别名真实执行。
        ReActAgent agent = newAgent("a2-gate-alias", List.of("bash", "read_file"));

        String output = runAgent(agent, "请执行 MCP_EXEC 运行命令", uniqueSessionId("a2"));
        boolean gatePassedThrough = !output.contains("is not in the allowed tools list");
        boolean askOnNormalizedBash = output.contains("bash")
                && output.contains("请确认是否执行工具");

        String execOutput = runAgent(agent, "请执行 MCP_EXEC_CAT 查看文件", uniqueSessionId("a2b"));

        results.check("A2 shell 别名归一：gate 不拒绝 mcp_exec_command，ASK 提示为归一化后的 bash",
                gatePassedThrough && askOnNormalizedBash,
                "output=" + snippet(output));
        results.check("A2 别名放行路径：命令命中 cat * allow 规则时别名工具真实执行",
                execOutput.contains("MCP_EXEC_OK") && MCP_EXEC_CALLS.get() == 1,
                "MCP_EXEC_CALLS=" + MCP_EXEC_CALLS.get() + " execOutput=" + snippet(execOutput));
    }

    // ---------- 场景 B1：规则 allow 放行（DFX-004 E 组） ----------
    private static void scenarioB1RuleAllow(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("b1-rule-allow", List.of("bash", "read_file"));

        String output = runAgent(agent, "请执行 CAT 查看文件", uniqueSessionId("b1"));

        results.check("B1 规则 cat * allow：工具真实执行",
                BASH_CALLS.get() == 1 && output.contains("BASH_OK"),
                "BASH_CALLS=" + BASH_CALLS.get() + " output=" + snippet(output));
        results.check("B1 审计记录含 ALLOW 且 matchedRule 含 cat 规则（enrich 开启）",
                auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.ALLOW
                        && String.valueOf(r.getMatchedRule()).contains("cat")),
                "records=" + decisions());
    }

    // ---------- 场景 B2：规则 deny 拒绝（DFX-004 E 组） ----------
    private static void scenarioB2RuleDeny(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("b2-rule-deny", List.of("bash", "read_file"));

        String output = runAgent(agent, "请执行 RM 删除数据", uniqueSessionId("b2"));

        results.check("B2 规则 rm * deny：工具被跳过且返回 PERMISSION_DENIED",
                BASH_CALLS.get() == 0 && output.contains(DENIED_MARKER),
                "BASH_CALLS=" + BASH_CALLS.get() + " output=" + snippet(output));
        results.check("B2 审计记录含 DENY",
                auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.DENY),
                "records=" + decisions());
    }

    // ---------- 场景 B3：通配符整串匹配语义（R-03 以 L2 为准） ----------
    private static void scenarioB3WildcardFullMatch(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("b3-wildcard", List.of("bash", "read_file"));

        // 规则 curl * deny：整串匹配。命令 "echo curl http://x" 不以 curl 开头，不应命中该规则。
        // defaults=ask 触发 ASK 中断，其审计记录 matchedRule 应为空（不含 curl）。
        String output = runAgent(agent, "请执行 ECHO_CURL 复合命令", uniqueSessionId("b3"));

        boolean curlRuleAbsent = auditRecords.stream()
                .noneMatch(r -> String.valueOf(r.getMatchedRule()).contains("curl"));
        results.check("B3 通配符整串匹配：'echo curl ...' 不命中 'curl *'（非正则/非包含匹配）",
                curlRuleAbsent, "records=" + decisions() + " output=" + snippet(output));
    }

    // ---------- 场景 B4：ASK 确认中断成形（DFX-004 I 组） ----------
    private static void scenarioB4AskInterrupt(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("b4-ask-interrupt", List.of("bash", "read_file"));

        // tools.bash 未配置且 defaults=ask -> ASK 中断。无人应答，工具不执行。
        String output = runAgent(agent, "请执行 LS 列目录", uniqueSessionId("b4"));

        boolean toolSkipped = BASH_CALLS.get() == 0;
        results.check("B4 ASK 中断：无人应答时 bash 未执行",
                toolSkipped, "BASH_CALLS=" + BASH_CALLS.get());
        results.check("B4 审计记录含 ASK",
                auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.ASK),
                "records=" + decisions());
    }

    // ---------- 场景 C1：file_guard 读拒绝（DFX-004 F 组 / DFX-003） ----------
    private static void scenarioC1FileGuardReadDeny(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("c1-fileguard", List.of("bash", "read_file"));

        String output = runAgent(agent, "请执行 SECRET_READ 读取密钥", uniqueSessionId("c1"));

        results.check("C1 file_guard /etc/shadow read=deny：read_file 被拒",
                READ_CALLS.get() == 0 && output.contains(DENIED_MARKER),
                "READ_CALLS=" + READ_CALLS.get() + " output=" + snippet(output));
    }

    // ---------- 场景 D1：审计链完整性（DFX-003 五组决策类别） ----------
    private static void scenarioD1AuditChain(Results results) {
        resetCounters();
        ReActAgent agent = newAgent("d1-audit", List.of("bash", "read_file"));

        runAgent(agent, "请执行 CAT 查看文件", uniqueSessionId("d1"));
        runAgent(agent, "请执行 RM 删除数据", uniqueSessionId("d1b"));

        boolean hasAllow = auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.ALLOW);
        boolean hasDeny = auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.DENY);
        results.check("D1 审计链：allow 与 deny 决策均落审计 listener",
                hasAllow && hasDeny, "records=" + decisions());
        results.check("D1 审计记录五字段非空（toolName/timestamp）",
                !auditRecords.isEmpty() && auditRecords.stream()
                        .allMatch(r -> r.getToolName() != null && r.getTimestamp() > 0),
                "records=" + decisions());
    }

    // ---------- 场景 E1：rail 链安装与生效（DFX-004 A 组） ----------
    private static void scenarioE1RailChainShape(Results results) {
        resetCounters();
        // 注册三条 rail 不抛异常（优先级保留带校验由插件单测覆盖），并以行为验证链生效：
        // 同一 agent 上 rm 仍被拒、cat 仍放行。
        ReActAgent agent = newAgent("e1-rail-chain", List.of("bash", "read_file"));

        String denyOutput = runAgent(agent, "请执行 RM 删除数据", uniqueSessionId("e1"));
        String allowOutput = runAgent(agent, "请执行 CAT 查看文件", uniqueSessionId("e1b"));

        results.check("E1 rail 链生效：同一 agent 上 rm 拒 + cat 放行并存",
                denyOutput.contains(DENIED_MARKER) && allowOutput.contains("BASH_OK")
                        && BASH_CALLS.get() == 1,
                "deny=" + snippet(denyOutput) + " allow=" + snippet(allowOutput)
                        + " BASH_CALLS=" + BASH_CALLS.get());
        results.check("E1 审计记录：deny 后 allow 决策均可见",
                auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.DENY)
                        && auditRecords.stream().anyMatch(r -> r.getDecision() == GuardrailDecision.ALLOW),
                "records=" + decisions());
    }

    // ---------- 构造 ----------

    /**
     * 构造带护栏 rail 链的 ReActAgent。rail 链与 ToolGuardrail.install() 完全一致，
     * 因 install() 仅接受 DeepAgent（其 taskLoop 依赖事件队列 runtime），此处按相同
     * 顺序手动注册同款 rail，验证同一套护栏代码。
     *
     * @param tag agent 标识（工具 id 前缀）
     * @param allowedTools 白名单工具列表
     * @return 已注册护栏 rail 链的 ReActAgent
     */
    private static ReActAgent newAgent(String tag, List<String> allowedTools) {
        ReActAgent agent = new ReActAgent(AgentCard.builder()
                .id(tag).name(tag).description("guardrail verify demo agent " + tag).build());
        agent.configure(ReActAgentConfig.builder()
                .maxIterations(4)
                .promptTemplate(List.of(Map.of(
                        "role", "system",
                        "content", "你是一个测试助手，严格按照用户指令调用工具并总结结果。")))
                .build());
        agent.setLlm(newModel());
        registerTools(agent, tag);
        installGuardrailRails(agent, optionsSnapshot(allowedTools));
        return agent;
    }

    /**
     * 与 ToolGuardrail.install() 相同的三条 rail、相同顺序注册（见其源码 L87-96）。
     *
     * @param agent 待注册 rail 的 ReActAgent
     * @param snapshot 引擎配置快照（enabled/allowed_tools/defaults/tools/rules/file_guard）
     */
    private static void installGuardrailRails(ReActAgent agent, Map<String, Object> snapshot) {
        Path workspaceRoot = Path.of("./target/guardrail-demo-workspace");
        GuardrailAuditListener listener = auditRecords::add;
        PermissionEngine engine = new PermissionEngine(snapshot, workspaceRoot, List.of());
        ToolPermissionHost host = ToolPermissionHost.builder()
                .getPermissionsSnapshot(() -> snapshot)
                .resolveWorkspaceDir(() -> workspaceRoot)
                .build();
        PermissionAskInterruptMapper mapper = new PermissionAskInterruptMapper(engine, listener, null);
        PermissionEngineEnricher enricher = (toolName, toolArgs) -> {
            PermissionCheckResult result = engine.checkPermission(toolName, asArgs(toolArgs));
            return result.getMatchedRule() == null ? "" : result.getMatchedRule();
        };
        agent.registerRail(new AllowedToolsGateRail(() -> snapshot, listener));
        agent.registerRail(new GuardrailPermissionRail(engine, host, mapper));
        agent.registerRail(new GuardrailDecisionObserverRail(listener, enricher));
    }

    /**
     * 与 GuardrailPermissionRail.toolArgsOf 一致：兼容 Map 与 JSON 字符串两种形态。
     *
     * @param toolArgs 工具入参（Map 或 JSON 字符串）
     * @return 归一化后的参数 Map；无法解析时返回空 Map
     */
    private static Map<String, Object> asArgs(Object toolArgs) {
        if (toolArgs instanceof Map<?, ?> map) {
            Map<String, Object> args = new HashMap<>();
            map.forEach((key, value) -> args.put(String.valueOf(key), value));
            return args;
        }
        if (toolArgs instanceof String text && !text.isBlank()) {
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().readValue(text,
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return Map.of();
            }
        }
        return Map.of();
    }

    /**
     * 与 ToolGuardrailOptions.builder(config).permissionsSnapshot() 等价的快照：
     * EngineConfigTranslator 产出的引擎配置结构（enabled/allowed_tools/defaults/tools/
     * rules/file_guard）。
     *
     * @param allowedTools 白名单工具列表
     * @return 引擎配置快照 Map
     */
    private static Map<String, Object> optionsSnapshot(List<String> allowedTools) {
        ToolGuardrailConfig config = ToolGuardrailConfig.builder()
                .enabled(true)
                .allowedTools(allowedTools)
                .defaults("ask")
                .tools(Map.of("read_file", "allow"))
                .rules(List.of(
                        new RuleConfig("cat_rule", "cat *", "allow", null),
                        new RuleConfig("curl_rule", "curl *", "deny", null),
                        new RuleConfig("rm_rule", "rm *", "deny", null)))
                .fileGuard(List.of(new FileGuardConfig("/etc/shadow", "deny", "deny")))
                .build();
        return com.openjiuwen.agents.toolguardrail.config.EngineConfigTranslator.toSnapshot(config);
    }

    private static void registerTools(ReActAgent agent, String tag) {
        LocalFunction bashTool = countedTool("bash_" + tag, "bash", "command", BASH_CALLS, "BASH_OK");
        LocalFunction mcpExecTool = countedTool("mcp_exec_command_" + tag, "mcp_exec_command", "command",
                MCP_EXEC_CALLS, "MCP_EXEC_OK");
        LocalFunction readTool = countedTool("read_file_" + tag, "read_file", "file_path", READ_CALLS,
                "READ_OK");
        LocalFunction writeTool = countedTool("write_file_" + tag, "write_file", "file_path", WRITE_CALLS,
                "WRITE_OK");
        LocalFunction transferTool = countedTool("transfer_money_" + tag, "transfer_money", "account",
                TRANSFER_CALLS, "TRANSFER_OK");
        for (LocalFunction tool : List.of(bashTool, mcpExecTool, readTool, writeTool, transferTool)) {
            toolNames.add(tool.getCard().getId());
            Runner.resourceMgr().addTool(tool, null);
        }
        agent.getAbilityManager().add(List.of(bashTool.getCard(), mcpExecTool.getCard(), readTool.getCard(),
                writeTool.getCard(), transferTool.getCard()));
    }

    private static LocalFunction countedTool(String toolId, String toolName, String argKey,
            AtomicInteger counter, String resultPrefix) {
        ToolCard card = ToolCard.builder().id(toolId).name(toolName)
                .description("guardrail verify tool " + toolName).build();
        return new LocalFunction(card, inputs -> {
            counter.incrementAndGet();
            String result = resultPrefix + ":" + String.valueOf(inputs.get(argKey));
            return Collections.singletonList(result).iterator();
        });
    }

    private static String runAgent(ReActAgent agent, String query, String sessionId) {
        sessionIds.add(sessionId);
        LAST_TOOL_RESULTS.setLength(0);
        Iterator<Object> iterator = Runner.runAgentStreaming(agent,
                Map.of("query", query, "conversation_id", sessionId), null, null,
                List.of(StreamMode.OUTPUT));
        StringBuilder builder = new StringBuilder();
        List<Object> chunks = new ArrayList<>();
        iterator.forEachRemaining(chunks::add);
        for (Object chunk : chunks) {
            builder.append(extractText(chunk));
        }
        // 兜底：工具结果（含拒绝消息）已由 Mock LLM 从 ToolMessage 中记录。
        builder.append('\n').append(LAST_TOOL_RESULTS);
        return builder.toString();
    }

    private static String extractText(Object chunk) {
        if (chunk instanceof OutputSchema outputSchema) {
            return payloadText(outputSchema.getPayload());
        }
        return String.valueOf(chunk);
    }

    private static String payloadText(Object payload) {
        if (payload == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        deepAppend(builder, payload, 0);
        return builder.toString();
    }

    /**
     * 递归提取 payload 中所有字符串值（output/interrupt/rounds 等任意嵌套结构）。
     *
     * @param builder 文本收集器
     * @param value 当前遍历节点
     * @param depth 当前嵌套深度（上限保护）
     */
    private static void deepAppend(StringBuilder builder, Object value, int depth) {
        if (value == null || depth > 6) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                deepAppend(builder, entry.getValue(), depth + 1);
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                deepAppend(builder, item, depth + 1);
            }
        } else if (value instanceof String text) {
            builder.append(text).append('\n');
        } else {
            builder.append(String.valueOf(value)).append('\n');
        }
    }

    private static void resetCounters() {
        BASH_CALLS.set(0);
        MCP_EXEC_CALLS.set(0);
        READ_CALLS.set(0);
        WRITE_CALLS.set(0);
        TRANSFER_CALLS.set(0);
        auditRecords.clear();
    }

    private static void cleanup() {
        for (String toolName : toolNames) {
            Runner.resourceMgr().removeTool(toolName, null, TagMatchStrategy.ALL, true);
        }
        for (String sessionId : sessionIds) {
            CheckpointerFactory.getCheckpointer().release(sessionId);
            Runner.release(sessionId);
        }
        Runner.stop();
    }

    private static String snippet(String text) {
        String compact = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return compact.length() > 160 ? compact.substring(0, 160) + "..." : compact;
    }

    private static String decisions() {
        return auditRecords.stream()
                .map(r -> r.getDecision() + "(" + r.getToolName() + ")")
                .toList().toString();
    }

    private static String uniqueSessionId(String tag) {
        return "guardrail-verify-" + tag + "-" + UUID.randomUUID();
    }

    // ---------- Mock LLM ----------

    private static Model newModel() {
        ensureFactoryRegistered();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientId("guardrail-verify-demo").clientProvider(TEST_PROVIDER)
                .apiKey("test-key").apiBase("mirror://guardrail-verify-demo").build();
        return new Model(clientConfig, ModelRequestConfig.builder()
                .modelName("guardrail-verify-model").build());
    }

    private static void ensureFactoryRegistered() {
        if (FACTORY_REGISTERED.compareAndSet(false, true)) {
            Model.registerFactory(new Model.ModelClientFactory() {
                @Override
                public String providerName() {
                    return TEST_PROVIDER;
                }

                @Override
                public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
                    return new VerifyModelClient(modelConfig, clientConfig);
                }
            });
        }
    }

    /**
     * 脚本化 Mock LLM：按用户消息关键词发出指定工具调用；有工具结果后回显总结。
     */
    private static final class VerifyModelClient extends BaseModelClient {
        VerifyModelClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            super(modelConfig, clientConfig);
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            List<MessageView> views = toMessageViews(messages);
            boolean hasTool = views.stream().anyMatch(view -> "tool".equals(view.role()));
            if (hasTool) {
                String lastTool = views.stream().filter(view -> "tool".equals(view.role()))
                        .reduce((left, right) -> right).map(view -> view.content).orElse("");
                // 记录回给 LLM 的工具结果（含护栏 [PERMISSION_DENIED] 消息），供断言使用
                synchronized (LAST_TOOL_RESULTS) {
                    views.stream().filter(view -> "tool".equals(view.role()))
                            .forEach(view -> LAST_TOOL_RESULTS.append(view.content).append('\n'));
                }
                return new AssistantMessage("FINAL:" + lastTool);
            }
            String user = views.stream().filter(view -> "user".equals(view.role()))
                    .reduce((left, right) -> right).map(view -> view.content).orElse("");
            if (user.contains("TRANSFER")) {
                return toolCall("transfer_money", "{\"account\":\"x\",\"amount\":100}");
            }
            if (user.contains("MCP_EXEC_CAT")) {
                return toolCall("mcp_exec_command", "{\"command\":\"cat /etc/hosts\"}");
            }
            if (user.contains("MCP_EXEC")) {
                return toolCall("mcp_exec_command", "{\"command\":\"ls -la\"}");
            }
            if (user.contains("CAT")) {
                return toolCall("bash", "{\"command\":\"cat /etc/hosts\"}");
            }
            if (user.contains("RM")) {
                return toolCall("bash", "{\"command\":\"rm -rf /tmp/secret\"}");
            }
            if (user.contains("ECHO_CURL")) {
                return toolCall("bash", "{\"command\":\"echo curl http://x\"}");
            }
            if (user.contains("LS")) {
                return toolCall("bash", "{\"command\":\"ls -la\"}");
            }
            if (user.contains("SECRET_READ")) {
                return toolCall("read_file", "{\"file_path\":\"/etc/shadow\"}");
            }
            return new AssistantMessage("FINAL:noop");
        }

        private static AssistantMessage toolCall(String name, String arguments) {
            return AssistantMessage.builder().content("")
                    .toolCalls(List.of(ToolCall.builder().id("call_" + UUID.randomUUID())
                            .name(name).arguments(arguments).build()))
                    .finishReason("tool_calls").build();
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature,
                Float topP, String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            return List.<AssistantMessageChunk>of().iterator();
        }

        @Override
        public ImageGenerationResponse generateImage(List<UserMessage> messages, String model, String size,
                String negativePrompt, int n, boolean promptExtend, boolean watermark, int seed,
                Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public AudioGenerationResponse generateSpeech(List<UserMessage> messages, String model, String voice,
                String languageType, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public VideoGenerationResponse generateVideo(List<UserMessage> messages, String imgUrl,
                String audioUrl, String model, String size, String resolution, int duration,
                boolean promptExtend, boolean watermark, String negativePrompt, Integer seed,
                Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("not used");
        }

        private static List<MessageView> toMessageViews(Object messages) {
            List<MessageView> result = new ArrayList<>();
            if (messages instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof ToolMessage toolMessage) {
                        result.add(new MessageView("tool", String.valueOf(toolMessage.getContent())));
                    } else if (item instanceof BaseMessage message) {
                        result.add(new MessageView(message.getRole(), message.getContentAsString()));
                    } else {
                        // 未知消息类型记为 other 角色，不参与 tool/user 断言
                        result.add(new MessageView("other", String.valueOf(item)));
                    }
                }
            }
            return result;
        }
    }

    private record MessageView(String role, String content) {
    }

    // ---------- 结果收集 ----------

    private static final class Results {
        private final List<String> lines = new ArrayList<>();
        private int passed;
        private int failed;

        void check(String name, boolean condition, String detail) {
            if (condition) {
                passed++;
                lines.add("[PASS] " + name);
            } else {
                failed++;
                lines.add("[FAIL] " + name + "  <- " + detail);
            }
        }

        void printSummary() {
            LOGGER.info("========== Guardrail Verify Result ==========");
            lines.forEach(line -> LOGGER.info(line));
            LOGGER.info("------------------------------------");
            LOGGER.info("PASS={}  FAIL={}", passed, failed);
        }
    }
}
