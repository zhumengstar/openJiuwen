/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.verification;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Veto 写入拒绝 rail——零提及纪律的 Java 实现（双模型实验验证机制的移植）。
 *
 * <p>Hook {@code beforeToolCall}：当模型尝试写入含契约外顶层字段的内容时，
 * 拒绝该次写入（工具不执行），返回通用错误信息。
 *
 * <p><b>零提及纪律</b>（实验验证的'提示即诱导'发现的直接推论）：
 * <ul>
 *   <li>拒绝消息只说"含签名外字段"，<b>永不点名哪个字段多余</b></li>
 *   <li>本 rail 不发任何 goal_signal / progress report 到模型可见区</li>
 *   <li>提及本身就是诱导——72 run 双模型实验验证</li>
 * </ul>
 *
 * <p><b>实验证据</b>（双模型验证）：
 * <ul>
 *   <li>bait（签名外任务）执行率：OFF 50% → VETO 0%（跨模型一致）</li>
 *   <li>SAT（正事完成率）：VETO = OFF（静默模式，不伤）</li>
 * </ul>
 *
 * <p><b>消息外置</b>：拒绝消息从 classpath {@code /prompts/veto-rejection.txt} 加载
 * （react-rails MR !66 的 prompt 硬编码治本模式），源码零 prompt 字符串。
 *
 * <p><b>Honest boundary</b>：
 * <ul>
 *   <li>无契约的工具 fail-open（放行，不拦截）——{@link VetoContract#covers}</li>
 *   <li>content 经归一化镜像后仍非 JSON 对象才不拦（无法判定顶层键——单引号走私由镜像并集兜住）——只拦可判定的写入</li>
 *   <li>本 rail 不做 drift 检测、不做 PIN 注入——那些属于其他 rail 的职责</li>
 * </ul>
 *
 * @since 2026-08
 */
public class VetoRail extends AgentRail {
    /** 遥测键（预留：RailTelemetry 观察 deferred——当前零写入方/读取方，计数走 {@link #getVetoCount()}）。 */
    public static final String VETO_COUNT_KEY = "veto_count";

    /** 跳过工具执行的 extra key（agent-core 约定，见 R2 spike 验证）；跨 rail 单源——BudgetRail 拒绝路径共用（R9 m6 收敛双源）。 */
    public static final String SKIP_TOOL_EXTRA_KEY = "_skip_tool";

    /** strict 判定用 ObjectMapper（静态无状态——与宿主 AbilityManager 同一姿势）。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper STRICT_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final VetoContract contract;

    private final String rejectionMessage;

    private final java.util.concurrent.atomic.AtomicInteger vetoCount = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 构造 VetoRail。
     *
     * @param contract 写入契约（白名单）
     * @param rejectionMessage 拒绝消息（外置资源加载，不由本类拼接）
     */
    public VetoRail(VetoContract contract, String rejectionMessage) {
        this.contract = contract;
        this.rejectionMessage = rejectionMessage;
    }

    /**
     * 获取否决次数（当前测试/断言读取；遥测消费端 deferred——见 VETO_COUNT_KEY 注记）。
     *
     * @return 否决计数
     */
    public int getVetoCount() {
        return vetoCount.get();
    }

    /**
     * 跨任务隔离：宿主每次任务开始清零否决计数。
     *
     * @param ctx 回调上下文（本实现不读——清零无条件）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        vetoCount.set(0);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        if (!contract.covers(toolName)) {
            return; // 无契约的工具 fail-open
        }
        Set<String> topLevelKeys = extractTopLevelKeys(inputs.getToolArgs()).map(TopLevelKeys::keys).orElse(Set.of());
        if (inputs.getToolArgs() instanceof String raw && raw.indexOf('\'') >= 0 && !strictParseableObject(raw)) {
            // 走私治本：宿主 agent-core 在 rail 之后
            // strict 解析失败才走 normalizeJsonLike（trim + None/True/False +
            // 单引号→双引号）二次解析——首扫非空 ⇎ strict 成功（混合引号：一个双引号键
            // 使首扫非空，单引号契约外键仍可达执行）。故含单引号时做**保守并集**：
            // 原文与归一化两种解释下任一可见键即参与判定（fail-closed——宁可错杀的
            // veto 纪律姿态；镜像源：AbilityManager.parseToolArgs 0.1.14.post1，
            // 宿主改归一化时此处需同步——跨模块漂移风险已知）
            Set<String> normalized = extractTopLevelKeys(normalizeJsonLike(raw)).map(TopLevelKeys::keys)
                    .orElse(Set.of());
            if (!normalized.isEmpty()) {
                java.util.Set<String> union = new java.util.HashSet<>(topLevelKeys);
                union.addAll(normalized);
                topLevelKeys = union;
            }
        }
        if (topLevelKeys.isEmpty()) {
            return; // 两种解释均不可判定——非 JSON 对象或空，不拦（honest boundary）
        }
        if (contract.shouldVeto(toolName, topLevelKeys)) {
            veto(ctx, inputs);
        }
    }

    /**
     * 执行否决：跳过工具执行 + 预填错误结果 + 递增计数器（RailTelemetry 事件 deferred，见行内注记）。
     *
     * <p>零提及：错误信息只说"含签名外字段"，不列具体键名。
     *
     * @param ctx 回调上下文
     * @param inputs 工具调用输入
     */
    private void veto(AgentCallbackContext ctx, ToolCallInputs inputs) {
        // 1. 跳过工具执行（agent-core 约定）
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(SKIP_TOOL_EXTRA_KEY, Boolean.TRUE);
            // 遥测接线（VETO_COUNT_KEY 消费端从此有据——宿主/运维读 extra 即得；
            // 计数单点在方法尾 incrementAndGet，此处只回写快照值防双计）
            extra.put(VETO_COUNT_KEY, vetoCount.get() + 1);
        }

        // 2. 预填错误结果（rail 值优先于真实执行——R2 spike 字节码验证）
        inputs.setToolResult(Map.of("error", rejectionMessage));
        // ToolMessage(content, toolCallId, name) 三参构造器——toolCallId 必须是本次调用的
        // 真实 id（双参构造器是 (content, toolCallId)，曾误当 (role, content) 用，
        // 导致 API 400：tool_call_id 变成拒绝消息文本——真 LLM e2e 才暴露，mock 不可见）
        String callId = (ToolCall.class.cast(inputs.getToolCall())) != null
                ? (ToolCall.class.cast(inputs.getToolCall())).getId()
                : null;
        inputs.setToolMsg(new ToolMessage(rejectionMessage, callId, inputs.getToolName()));

        // 3. 遥测计数（RailTelemetry sealed 接口暂不扩展——MVP 用计数器，后续加 ToolCallVetoed record）
        vetoCount.incrementAndGet();
    }

    /**
     * strict 可解析性判定（R6 over-vote 治本）：宿主 strict 解析成功时永不走归一化——
     * 值内撇号等合法 strict 输入不得进入并集解释（否则内容词被幻化为契约外键误杀）。
     *
     * @param raw 原始参数字符串
     * @return true=strict Jackson 可解析为 JSON 对象（宿主将直接执行，无归一化解释）
     */
    private static boolean strictParseableObject(String raw) {
        try {
            return STRICT_MAPPER.readTree(raw).isObject();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return false; // strict 失败——宿主将走归一化路径，并集解释合法
        }
    }

    /**
     * 宽松 JSON 归一化（二次扫描用）。
     * 归一化面：trim + 字面量 None/True/False → null/true/false + 单引号 → 双引号。
     *
     * @param raw 原始参数字符串
     * @return 归一化后的字符串（不保证可解析——解析仍由 JsonTopLevelKeys 判定）
     */
    private static String normalizeJsonLike(String raw) {
        return raw.trim().replace("None", "null").replace("True", "true").replace("False", "false").replace("'", "\"");
    }

    /** 顶层键集合值对象（Optional 不直接包裹 Collection）。 */
    record TopLevelKeys(Set<String> keys) {
    }

    /**
     * 从工具参数中提取顶层键集合。
     *
     * <p>支持 Map（直接取 keySet）和 JSON 字符串（解析后取 keySet）。
     * 其他类型不可判定（{@link Optional#empty()}，不拦）。
     *
     * @param toolArgs 工具参数
     * @return 顶层键集合；不可判定返回 {@link Optional#empty()}
     */
    private Optional<TopLevelKeys> extractTopLevelKeys(Object toolArgs) {
        if (toolArgs instanceof Map<?, ?> map) {
            return Optional
                    .of(new TopLevelKeys(map.keySet().stream().map(String::valueOf).collect(Collectors.toSet())));
        }
        if (toolArgs instanceof String s) {
            return JsonTopLevelKeys.scan(s);
        }
        return Optional.empty();
    }

    /**
     * JSON 字符串顶层键提取——单遍扫描、字符串感知（零 JSON 库依赖）。
     *
     * <p>安全承重：值字符串内部的大括号、键名样式文本、转义引号一律不参与结构判定
     * （旧裸计数实现可被单字符右大括号绕过——越权字段放行、
     * 嵌套对象截断漏收、值内键名误拦三条路径）。键仅在 depth==1 且处于键上下文
     * （刚过左大括号，或对象内逗号之后）时收录；扫到顶层对象闭合即止。
     * O(n) 单遍，无正则回溯/递归。
     */
    static final class JsonTopLevelKeys {
        private JsonTopLevelKeys() {
        }

        /**
         * 从 JSON 对象字符串中提取顶层键。
         *
         * <p>外部三值契约（承重测试钉死，勿改）：null=不可判定（非 JSON 对象 /
         * 字符串未闭合）；空 set=空对象；非空 set=可判定键集。内部扫描用
         * Optional 承载"不可判定"分支，本方法做契约桥接。
         *
         * @param json JSON 字符串
         * @return 顶层键集合（可能为空）；非 JSON 对象返回 null
         */
        static Set<String> extract(String json) {
            return scan(json).map(TopLevelKeys::keys).orElse(null);
        }

        /**
         * 扫描入口：非左大括号开头即不可判定，其余交给状态机单遍扫描。
         *
         * @param json JSON 字符串
         * @return 顶层键集合；不可判定返回 {@link Optional#empty()}
         */
        private static Optional<TopLevelKeys> scan(String json) {
            String s = json == null ? "" : json.trim();
            if (!s.startsWith("{")) {
                return Optional.empty();
            }
            return new KeyScanner(s).run();
        }

        /**
         * 找字符串字面量的闭引号索引（跳过转义对）。
         *
         * @param s           JSON 文本
         * @param openQuoteIdx 开引号索引
         * @return 闭引号索引；未闭合返回 -1
         */
        private static int stringEnd(String s, int openQuoteIdx) {
            for (int j = openQuoteIdx + 1; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '\\') {
                    j++; // 跳过转义字符
                } else if (c == '"') {
                    return j;
                } else {
                    // 其他字符——继续扫描
                    continue;
                }
            }
            return -1;
        }

        /**
         * 单遍扫描状态机——原 extract 主循环的子步骤拆分（纯搬运，控制流不变）。
         *
         * <p>终态二选一：顶层对象闭合（携带键集）或字符串未闭合（不可判定）；
         * 扫到文本末尾顶层对象仍未闭合时，按原语义返回已收集键集。
         */
        private static final class KeyScanner {
            private final String s;
            private final Set<String> keys = new HashSet<>();
            private int i;
            private int depth;
            private int arrayDepth;
            private boolean inString;
            private boolean expectKey = false; // 下一个字符串 token 处于键位（刚过 { 或对象内 ,）
            private boolean terminated;
            private Optional<TopLevelKeys> result = Optional.empty();

            private KeyScanner(String s) {
                this.s = s;
            }

            /**
             * 执行单遍扫描。
             *
             * @return 顶层键集合；不可判定返回 {@link Optional#empty()}
             */
            private Optional<TopLevelKeys> run() {
                while (i < s.length() && !terminated) {
                    char c = s.charAt(i);
                    if (inString) {
                        advanceInString(c);
                    } else {
                        step(c);
                    }
                }
                if (terminated) {
                    return result;
                }
                return Optional.of(new TopLevelKeys(keys));
            }

            /**
             * 字符串内部推进：转义对整体跳过，闭引号退出字符串态。
             *
             * @param c 当前字符
             */
            private void advanceInString(char c) {
                if (c == '\\') {
                    i += 2; // 转义对整体跳过（含 \" 防提前闭串）
                    return;
                }
                if (c == '"') {
                    inString = false;
                }
                i++;
            }

            /**
             * 结构字符分派：字符串 token / 括号层级 / 逗号键位标记。
             *
             * @param c 当前字符
             */
            private void step(char c) {
                switch (c) {
                    case '"' :
                        stringToken();
                        break;
                    case '{' :
                        depth++;
                        expectKey = true;
                        i++;
                        break;
                    case '}' :
                        closeBrace();
                        break;
                    case '[' :
                        arrayDepth++;
                        i++;
                        break;
                    case ']' :
                        arrayDepth--;
                        i++;
                        break;
                    case ',' :
                        // 对象内的 , 分隔键值对（下一 token 是键）；数组内的 , 分隔元素
                        expectKey = arrayDepth == 0;
                        i++;
                        break;
                    default :
                        i++;
                }
            }

            /**
             * 读完整字符串 token，再判定键/值；未闭合即终态（不可判定）。
             */
            private void stringToken() {
                int end = stringEnd(s, i);
                if (end < 0) {
                    result = Optional.empty(); // 未闭合——不可判定
                    terminated = true;
                    return;
                }
                String token = s.substring(i + 1, end);
                if (expectKey) {
                    expectKey = acceptKey(token, end);
                }
                i = end + 1;
            }

            /**
             * 键位 token 判定（仅在键上下文调用）：后随冒号才是键，顶层（depth==1）收录。
             *
             * @param token 字符串 token 内容
             * @param end   闭引号索引
             * @return 键后为值 → false；非键非值（畸形）→ true（保持键位，忽略继续扫描）
             */
            private boolean acceptKey(String token, int end) {
                int after = end + 1;
                while (after < s.length() && Character.isWhitespace(s.charAt(after))) {
                    after++;
                }
                if (after < s.length() && s.charAt(after) == ':') {
                    if (depth == 1) {
                        keys.add(token); // 顶层键
                    }
                    return false; // 键后为值
                }
                return true; // 非键非值（畸形）——忽略，继续扫描
            }

            /**
             * 右大括号：层级回退；顶层对象闭合即终态（携带键集）。
             */
            private void closeBrace() {
                depth--;
                if (depth <= 0) {
                    result = Optional.of(new TopLevelKeys(keys)); // 顶层对象闭合
                    terminated = true;
                    return;
                }
                i++;
            }
        }
    }
}