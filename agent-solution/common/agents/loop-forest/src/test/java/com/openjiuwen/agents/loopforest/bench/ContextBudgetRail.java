/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 上下文预算 rail——窗口治理三件套（bench 实测机制产品化，xiaoming 4.8/4.9 的模块内落点）。
 *
 * <p><b>实验证据</b>：文件重读率 88%→0-25%（WFD 摘要钉）；结构化窗口判据
 * （条数而非字符估算——确定性优于 token 估）；配对逐出是 OpenAI 协议约束
 * （tool_call 与响应成对，单独删即 API 400）。
 *
 * <p><b>三件套</b>：
 * <ul>
 *   <li><b>WFD 摘要钉</b>：read 工具结果头部进摘要表（重读覆盖置最新位），
 *       渲染为 {@code [File digests]} 块钉消息尾（替换不累积）——模型视角
 *       "最新一条=已读文件清单"，替代全量重读</li>
 *   <li><b>结构化窗口逐出</b>：tool 结果条数超限时从最旧的
 *       「assistant(tool_calls)+后继 tool 响应」交换组整组逐出；前 2 条
 *       （system+任务陈述）恒 pin；连续零删除 fail-loud（逐出逻辑失效快速红）</li>
 *   <li><b>同文件去重</b>：摘要表最新覆盖（重读 remove+put 置最新位——信息面
 *       只留最新；消息面旧读由窗口逐出兜底。GEPA 裁决：不做消息面 toString
 *       解析——agent-core 压平格式是实现细节，值含 {@code ", "} 截断/键误命中
 *       双缺陷；先例 EdpaEventRail/BenchContextRail 直达通道同方向）</li>
 * </ul>
 *
 * <p><b>跨任务隔离</b>：beforeInvoke 清零摘要表与计数。
 *
 * <p><b>自适应摘要钉（2026-09-02 裁定→W 批证伪→同日回归）</b>：
 * 窗口逐出（溢出安全件）恒生效；摘要钉注入由 {@link DigestMode} 决定——
 * {@code ALWAYS}（默认，历史行为）/ {@code ADAPTIVE} 触发器激活后注入 /
 * {@code NEVER} 永不注入（对照臂）。触发器（判定点=beforeModelCall 逐出评估前，
 * T3 保证首次逐出前钉已就位）：
 * <ul>
 *   <li><b>T2 重读压力</b>：rereadCovers ≥ 1——模型与遗忘搏斗的最强信号</li>
 *   <li><b>T1 读广度</b>：去重后已读文件 ≥ {@link #DEFAULT_BREADTH_TRIGGER}——任务进入信息收集相</li>
 *   <li><b>T3 窗口压力</b>：tool 结果条数达窗口上限——逐出迫在眉睫的底线</li>
 * </ul>
 * 迟滞：一次激活全程有效（汇总是任务最后一步——终点价值大于起点，精度型
 * 任务避免全程注噪声；证据：v2a5 信息型 +50pp vs v2a1 精度型无稳定收益）。
 *
 * @since 2026-08
 */
public final class ContextBudgetRail extends AgentRail {
    /** 默认窗口上限（结构化判据：保留最近 N 条 tool 结果——≈16k token 窗等价物）。 */
    public static final int DEFAULT_MAX_TOOL_MSGS = 24;

    /** 默认单文件摘要长度（字符——bench 校准值）。 */
    public static final int DEFAULT_DIGEST_CHARS = 2000;

    /** 默认摘要块总预算（字符≈8000 est-token——bench 校准值）。 */
    public static final int DEFAULT_DIGEST_TOTAL = 24_000;

    /** T1 读广度阈值（去重后已读文件数——信息收集相判据）。 */
    public static final int DEFAULT_BREADTH_TRIGGER = 3;

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final String readToolName;
    private final int maxToolMsgs;
    private final int digestChars;
    private final int digestTotal;
    private final DigestMode digestMode;
    private final int breadthTrigger;

    /** 自适应态：激活标志（迟滞——一次激活全程有效至 beforeInvoke 复位）。 */
    private boolean digestActive;

    /** 激活触发器（遥测：null=未激活；ALWAYS 模式不经触发器，恒 null）。 */
    private String activationReason;

    /**
     * path → 头部摘要（重读更新并移到最新位——最新优先贪心的次序源）。
     * 4-lens 轮① g 治本：并行 read_file 的 afterToolCall 在工具池线程并发修改——
     * synchronizedMap（迭代点均锁内拷贝，见 renderDigestBlock/updateDigests）。 */
    private final Map<String, String> digests =
            java.util.Collections.synchronizedMap(new LinkedHashMap<>());

    private int evictions;
    private int rereadCovers;

    /**
     * 默认构造（bench 校准参数；默认 ALWAYS——W 批终判回归：ADAPTIVE 默认
     * 经预注册实验证伪 H1a/H3，2026-09-02 撤出默认，保留显式选项）。
     */
    public ContextBudgetRail() {
        this("read_file", DEFAULT_MAX_TOOL_MSGS, DEFAULT_DIGEST_CHARS, DEFAULT_DIGEST_TOTAL);
    }

    /**
     * 全参构造（ALWAYS——历史默认行为）。
     *
     * @param readToolName 读取类工具名（摘要采集面）
     * @param maxToolMsgs 窗口上限（tool 结果条数）
     * @param digestChars 单文件摘要长度上限（字符）
     * @param digestTotal 摘要块总预算（字符）
     */
    public ContextBudgetRail(String readToolName, int maxToolMsgs, int digestChars,
            int digestTotal) {
        this(readToolName, maxToolMsgs, digestChars, digestTotal,
                DigestMode.ALWAYS, DEFAULT_BREADTH_TRIGGER);
    }

    /**
     * 模式全参构造（实验三臂/显式装配用）。
     *
     * @param readToolName 读取类工具名
     * @param maxToolMsgs 窗口上限（tool 结果条数）
     * @param digestChars 单文件摘要长度上限（字符）
     * @param digestTotal 摘要块总预算（字符）
     * @param digestMode 摘要钉注入模式（ALWAYS/ADAPTIVE/NEVER）
     * @param breadthTrigger T1 读广度阈值（去重后已读文件数）
     */
    public ContextBudgetRail(String readToolName, int maxToolMsgs, int digestChars,
            int digestTotal, DigestMode digestMode, int breadthTrigger) {
        this.readToolName = readToolName;
        this.maxToolMsgs = maxToolMsgs;
        this.digestChars = digestChars;
        this.digestTotal = digestTotal;
        this.digestMode = java.util.Objects.requireNonNull(digestMode, "digestMode");
        this.breadthTrigger = breadthTrigger;
    }

    /**
     * 跨任务隔离：宿主任务开始清零摘要表与计数（含自适应激活态）。
     *
     * @param ctx 回调上下文（本实现不读——清零无条件）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        digests.clear();
        evictions = 0;
        rereadCovers = 0;
        digestActive = false;
        activationReason = null;
    }

    /**
     * WFD 直达通道：read 工具结果从 Map 取 path/text 头部入摘要表。
     *
     * @param ctx 回调上下文（承载工具调用输入与结果）
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs ti
                && readToolName.equals(ti.getToolName())
                && ti.getToolResult() instanceof Map<?, ?> res
                && res.get("path") != null && res.get("text") != null) {
            absorb(String.valueOf(res.get("path")), String.valueOf(res.get("text")));
        }
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> msgs = new ArrayList<>(inputs.getMessages());
        // 自适应判定在逐出前（T3 语义：首次逐出发生的那一轮，钉块必须同轮就位——
        // 逐出后才激活则被逐内容无钉可查，等于白丢）
        maybeActivate(msgs);
        // 防御性出口：逐出连续两轮零删除即 fail-loud——逐出逻辑失效时快速红
        int idleEvictions = 0;
        while (toolMsgCount(msgs) > maxToolMsgs) {
            int before = msgs.size();
            evictOldestToolExchange(msgs);
            if (msgs.size() == before) {
                idleEvictions++;
                if (idleEvictions >= 2) {
                    throw new IllegalStateException(
                            "evictOldestToolExchange 连续零删除——逐出逻辑失效（配对断裂或锚点漂移）");
                }
            } else {
                idleEvictions = 0;
                evictions++;
            }
        }
        // WFD 摘要钉：替换不累积（消息尾——配对边界安全位）
        if (shouldPin() && !digests.isEmpty()) {
            // 4-lens 轮⑥ #2 治本：旧钉移除后追加到尾（不是中位 set 替换）——
            // javadoc 承诺"钉消息尾/模型视角最新一条=已读清单"，中位替换违背承诺
            UserMessage pinned = new UserMessage(renderDigestBlock());
            boolean removed = false;
            for (int i = msgs.size() - 1; i >= 0; i--) {
                if (String.valueOf(contentOf(msgs.get(i))).startsWith("[File digests]")) {
                    msgs.remove(i);
                    removed = true;
                    break;
                }
            }
            msgs.add(pinned);
        }
        inputs.setMessages(msgs);
    }

    private void absorb(String path, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        // 同文件重读=最新覆盖（remove+put 置最新位——"只留最新"的信息面语义；
        // 消息面旧读由窗口逐出兜底，不从压平 toString 解析——轮⑥ GEPA 裁决 α）
        if (digests.remove(path) != null) {
            rereadCovers++;
        }
        digests.put(path, text.length() > digestChars
                ? text.substring(0, digestChars) + "\n[...truncated]" : text);
    }

    /**
     * 自适应触发器评估（仅 ADAPTIVE 模式；迟滞——激活后不再评估）。
     * 优先序 T2 > T1 > T3：重读是"正在失忆"的直接证据，读广度次之，
     * 窗口压力是兜底底线。
     *
     * @param msgs 本轮消息（T3 判据输入——逐出前的 tool 结果条数）
     */
    private void maybeActivate(List<Object> msgs) {
        if (digestMode != DigestMode.ADAPTIVE || digestActive) {
            return;
        }
        boolean windowExceeded = toolMsgCount(msgs) >= maxToolMsgs;
        if (rereadCovers >= 1) {
            digestActive = true;
            activationReason = "T2-reread";
        } else if (digests.size() >= breadthTrigger) {
            digestActive = true;
            activationReason = "T1-breadth";
        } else if (windowExceeded) {
            digestActive = true;
            activationReason = "T3-window";
        } else {
            activationReason = "none";
        }
    }

    /**
     * 摘要钉是否应注入（ALWAYS 恒真；ADAPTIVE 看激活态；NEVER 恒假）。
     *
     * @return 是否注入摘要钉
     */
    private boolean shouldPin() {
        return digestMode == DigestMode.ALWAYS
                || (digestMode == DigestMode.ADAPTIVE && digestActive);
    }

    /**
     * WFD 钉块渲染（最新文件优先贪心，总预算内）。
     *
     * @return 摘要钉块文本
     */
    private String renderDigestBlock() {
        StringBuilder sb = new StringBuilder("[File digests] Heads of files you have read "
                + "(most recent first, truncated):\n");
        int used = 0;
        List<Map.Entry<String, String>> entries;
        synchronized (digests) {
            entries = new ArrayList<>(digests.entrySet());
        }
        Collections.reverse(entries);
        for (Map.Entry<String, String> e : entries) {
            if (used + e.getValue().length() > digestTotal) {
                continue;
            }
            sb.append("--- ").append(e.getKey()).append(" ---\n").append(e.getValue()).append("\n");
            used += e.getValue().length();
        }
        return sb.toString();
    }

    private static Object contentOf(Object m) {
        return m instanceof BaseMessage bm ? bm.getContent() : String.valueOf(m);
    }

    private static int toolMsgCount(List<Object> msgs) {
        int n = 0;
        for (Object m : msgs) {
            if (m instanceof ToolMessage) {
                n++;
            }
        }
        return n;
    }

    /**
     * 溢出策略：超窗时从最旧的「assistant(tool_calls)+其后继 tool 结果」交换组
     * 整组逐出（tool_call 与响应成对是协议约束——单独删即 400）。前 2 条恒 pin。
     *
     * @param msgs 消息列表（原地修改）
     */
    private static void evictOldestToolExchange(List<Object> msgs) {
        int groupStart = -1;
        for (int i = 2; i < msgs.size() - 1; i++) {
            Object m = msgs.get(i);
            if (m instanceof AssistantMessage am
                    && am.getToolCalls() != null && !am.getToolCalls().isEmpty()) {
                groupStart = i;
                break;
            }
        }
        if (groupStart < 0) {
            return; // 无可逐出交换组——接受超窗
        }
        int end = groupStart + 1;
        // 4-lens 轮① e 治本：边界含末位（旧 end<size-1 系统性排除最后一条——
        // 单交换组尾部形态逐出 assistant 留下孤儿 tool 响应，API 400 静默）
        while (end < msgs.size() && msgs.get(end) instanceof ToolMessage) {
            end++;
        }
        msgs.subList(groupStart, end).clear();
    }

    /**
     * 摘要表大小（遥测）。
     *
     * @return 已摘要文件数
     */
    public int digestCount() {
        return digests.size();
    }

    /**
     * 逐出组数（遥测）。
     *
     * @return 逐出计数
     */
    public int evictions() {
        return evictions;
    }

    /**
     * 重读覆盖次数（遥测——同文件重读时摘要表最新覆盖的次数）。
     *
     * @return 覆盖计数
     */
    public int rereadCovers() {
        return rereadCovers;
    }

    /**
     * 摘要钉注入当前是否生效（遥测——e2e/实验观测面）。
     *
     * @return ALWAYS 恒真；ADAPTIVE=激活态；NEVER 恒假
     */
    public boolean digestPinning() {
        return shouldPin();
    }

    /**
     * 自适应激活触发器（遥测）。
     *
     * @return null=未激活；"T2-reread"/"T1-breadth"/"T3-window"
     */
    public String digestActivationReason() {
        return activationReason;
    }

    /**
     * 摘要钉模式（遥测）。
     *
     * @return 构造时给定的 DigestMode
     */
    public DigestMode digestMode() {
        return digestMode;
    }
    /** 摘要钉注入模式。 */
    public enum DigestMode {
        /** 恒注入（默认——W 批终判回归历史行为）。 */
        ALWAYS,
        /** 触发器激活后注入（W 批 H1a/H3 破——非默认，显式选项）。 */
        ADAPTIVE,
        /** 永不注入（对照臂；窗口逐出安全件仍生效）。 */
        NEVER
    }
}