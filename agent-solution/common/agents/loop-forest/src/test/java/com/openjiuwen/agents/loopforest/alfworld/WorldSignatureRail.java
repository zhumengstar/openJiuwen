/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 世界签名 rail——RevisitBench 的 signature 执法挂载（on 格挂载）。
 *
 * <p><b>单一真源</b>：世界状态的全部记忆（来过/死过/为什么/试过什么）
 * 存 {@link TraceForest}——每个到过的世界状态 = 森林一个分支
 * （{@code recordWorldFingerprint}），进入事件与动作尝试 = 该分支的
 * contributions 审计链（{@code enter} / {@code act|动作|结果}），
 * 死胡同 = {@code markBranch(DEADEND, pruneReason)}。本 rail 只持
 * 指纹→分支索引（可从森林重建，非真源）与执法计数。
 *
 * <p><b>决策锚</b>（第一性原理修正）：动作尝试记在<b>出发态</b>分支
 * 上——决策时可控的是（当前态，动作）对，确定性环境下它是结果的
 * 函数；该锚同时覆盖乒乓环（A↔B 第二圈即拦）。离线实证（ALFWorld
 * 失败轨迹 72 条）：出发态配对重复 16.12%（决策可拦的纯浪费）、
 * 观测重访 52.13%（死胡同记忆层的覆盖面）。
 *
 * <p>执法（on 格）：beforeToolCall 查当前态分支的 act 链——同
 * （出发态，动作）已试过 → 拒+注入改道备忘（检测+历史结果+任务
 * 上下文+frontier 自由度视图+死胡同归因，条件部分按可用性注入——
 * 事件触发非常驻：正常流零注入，只在重复检测时出手。死胡同态的
 * 新动作恒直通——拦截条件只认已试过的 (出发态, 动作) 对，死胡同
 * 信息只进备忘引导）。同状态最多拒 {@link #MAX_REJECTIONS} 次
 * （fail-open 逃生门，按状态指纹计额）。off 格不挂载本 rail。
 *
 * <p><b>生命周期与线程契约</b>：rail 与 episode 同生命周期（episodeId
 * 是指纹身份域，构造时定死）——每 episode 新建实例，勿跨 beginRun
 * 存活。跨组件共享世界记忆 = 消费方直连同一 TraceForest 并自建不含
 * episode 盐的语义指纹（参考 FinanceComplianceScenario 先例），不经
 * 本 rail。宿主对单轮多 tool_calls 并行派发——本 rail 以内部锁将
 * 两回调串行化（世界本被环境桥串行，锁零吞吐代价；锁保证状态机
 * 原子性，不保证转移次序等于完成次序——honest boundary）。
 *
 * @since 2026-09
 */
public final class WorldSignatureRail extends AgentRail {
    /** 同状态重入次数达到此值 → 标记死胡同。 */
    static final int DEADEND_ENTERINGS = 3;

    /** 同状态指纹最大拒绝次数（逃生门——状态级，v5.2 回退）。 */
    static final int MAX_REJECTIONS = 2;

    /** 进入事件注记。 */
    static final String ENTER_NOTE = "enter";

    /** 动作尝试注记前缀（act|动作|结果）。 */
    static final String ACT_PREFIX = "act|";

    /** 动作审计注记结果观测的截断长度（审计可读性）。 */
    private static final int AUDIT_OBS_LIMIT = 120;

    private final String episodeId;
    private final TraceForest forest;
    private final Map<String, String> branchByFp =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Integer> rejectionsByFp =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 拒绝遥测：累计拒绝备忘数（纯测量面——不参与执法）。 */
    private final java.util.concurrent.atomic.AtomicInteger rejectionCount =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 逃生舱遥测：fail-open 放行次数（MAX_REJECTIONS 耗尽后直通）。 */
    private final java.util.concurrent.atomic.AtomicInteger quotaExhaustCount =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 改道遵从遥测：被拒后同状态改发不同动作的次数（B6 探针）。 */
    private final java.util.concurrent.atomic.AtomicInteger redirectFollowCount =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 待遵从拒绝（fp → 最近被拒动作）——改道即消账。 */
    private final Map<String, String> pendingRejectedByFp =
            new java.util.concurrent.ConcurrentHashMap<>();

    private volatile String currentBranch = "";
    private final java.util.concurrent.atomic.AtomicInteger stepSeq =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 任务行（v5.3：initialize 时提取，备忘中注入——事件触发非常驻）。 */
    private volatile String taskLine = "";

    /** Frontier 投影器（v6-F：可达自由度的离散投影——前视感知）。 */
    private volatile FrontierProjector frontier;

    /** 回调串行化锁（并行工具派发下保 rail 状态机原子——见类 javadoc 线程契约）。 */
    private final Object callbackLock = new Object();

    /**
     * 挂载到指定 episode（自建森林——单 agent 单 episode 形态）。
     *
     * @param episodeId episode 标识（指纹隔离域——rail 生命周期与之绑定）
     */
    public WorldSignatureRail(final String episodeId) {
        this.episodeId = episodeId;
        this.forest = new TraceForest();
    }

    /**
     * episode 初始化：初始观测建根分支（首个动作的出发态）。
     *
     * @param initialObs reset 返回的初始观测
     */
    public void initialize(final String initialObs) {
        String branch = forest.addRoot(new LoopForestTrace(
                List.of(episodeId), LoopForestTrace.TerminalReason.PASSED, 0))
                .branchId();
        String fp = fingerprintOf(initialObs);
        forest.recordWorldFingerprint(branch, fp);
        forest.recordContribution(branch, ENTER_NOTE);
        branchByFp.put(fp, branch);
        currentBranch = branch;
        taskLine = extractTaskLine(initialObs);
        frontier = new FrontierProjector(initialObs);
    }

    /**
     * 从初始观测提取任务行（v5.3 纯函数，供单测锁定）。
     *
     * @param obs 初始观测
     * @return 任务文本或空串
     */
    static String extractTaskLine(final String obs) {
        if (obs == null) {
            return "";
        }
        int idx = obs.indexOf("Your task is to: ");
        if (idx < 0) {
            return "";
        }
        int end = obs.indexOf('\n', idx);
        return end < 0
                ? obs.substring(idx + "Your task is to: ".length())
                : obs.substring(idx + "Your task is to: ".length(), end);
    }

    @Override
    public void beforeToolCall(final AgentCallbackContext ctx) {
        synchronized (callbackLock) {
            guardAndReject(ctx);
        }
    }

    /**
     * 锁内执行：执法面守卫。
     *
     * @param ctx 回调上下文（非目标工具/无分支直通，act 链查重复，配额内拒）
     */
    private void guardAndReject(final AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs ti)
                || !"env_act".equals(ti.getToolName()) || currentBranch.isEmpty()) {
            return;
        }
        String fp = currentFingerprint();
        markRedirectFollowed(fp, actionOf(ti));
        String priorResult = priorResultOf(actionOf(ti));
        if (priorResult == null) {
            return;
        }
        // v5.2 回退状态级配额（v5.1 深审结论：对级配额误拦合法回程
        // → 13 个速胜翻转成挣扎败局 → won -4.5pp；状态级零 won 代价
        // 且 waste 6.5% 已是可接受水平——G(goal-in-obs) 杠杆更大）
        if (!tryAcquireRejectionQuota(fp)) {
            quotaExhaustCount.incrementAndGet();
            return;
        }
        rejectionCount.incrementAndGet();
        pendingRejectedByFp.put(fp, actionOf(ti));
        boolean deadend = forest.deadendByFingerprint(fp).isPresent();
        reject(ctx, ti, new RejectContext(actionOf(ti),
                priorResult, deadend, enteringsOf(fp)));
    }

    /**
     * 改道遵从记账：同状态下发出与最近被拒不同的动作即视为遵从并消账。
     *
     * @param fp 状态指纹
     * @param action 本次动作
     */
    private void markRedirectFollowed(final String fp, final String action) {
        String rejected = pendingRejectedByFp.get(fp);
        if (rejected != null && !rejected.equals(action)) {
            redirectFollowCount.incrementAndGet();
            pendingRejectedByFp.remove(fp);
        }
    }

    /**
     * 原子获取拒绝配额（检查与自增同一 compute 内——并发下不超上限）。
     *
     * @param fp 状态指纹
     * @return true=额度内已计一次；false=配额已耗尽（fail-open 放行）
     */
    private boolean tryAcquireRejectionQuota(final String fp) {
        java.util.concurrent.atomic.AtomicBoolean acquired =
                new java.util.concurrent.atomic.AtomicBoolean();
        rejectionsByFp.compute(fp, (k, v) -> {
            int used = v == null ? 0 : v;
            if (used >= MAX_REJECTIONS) {
                acquired.set(false);
                return v;
            }
            acquired.set(true);
            return used + 1;
        });
        return acquired.get();
    }

    @Override
    public void afterToolCall(final AgentCallbackContext ctx) {
        synchronized (callbackLock) {
            guardAndRecord(ctx);
        }
    }

    /**
     * 锁内执行：记账面守卫。
     *
     * @param ctx 回调上下文（rejected/error 回执直通，act 锚记账+状态转移+死胡同阈值）
     */
    private void guardAndRecord(final AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs ti)
                || !"env_act".equals(ti.getToolName()) || currentBranch.isEmpty()) {
            return;
        }
        // 防御性契约（veto 语义不依赖框架分发序）：拒绝回执（本 rail 的
        // rejected 标记）与环境错误（桥/传输故障）都不是世界观测——
        // 入指纹域即污染状态身份（拒绝备忘会被当成新状态、执法锚漂移）
        if (isRejectedOrError(ti.getToolResult())) {
            return;
        }
        String action = actionOf(ti);
        String obs = obsOf(ti.getToolResult());
        // 决策锚：动作尝试记在出发态分支（当前态）的审计链
        forest.recordContribution(currentBranch, ACT_PREFIX + action + "|"
                + truncate(obs));
        String fp = fingerprintOf(obs);
        // computeIfAbsent：映射内外部副作用（addFork/指纹登记）——锁内
        // 单写者下收敛"同指纹并发双建分支"的 check-then-act 竞态
        String target = branchByFp.computeIfAbsent(fp, k -> {
            String b = forest.addFork(currentBranch,
                    stepSeq.incrementAndGet(), new LoopForestTrace(
                    List.of(episodeId), LoopForestTrace.TerminalReason.PASSED, 0))
                    .branchId();
            forest.recordWorldFingerprint(b, k);
            return b;
        });
        if (fp.equals(currentFingerprint())) {
            // 原地踏步（观测未变）不重复记 enter
            currentBranch = target;
            markDeadendIfThreshold(fp, target);
            if (frontier != null) {
                frontier.recordObs(obs);
            }
            return;
        }
        forest.recordContribution(target, ENTER_NOTE);
        currentBranch = target;
        markDeadendIfThreshold(fp, target);
        // v6-F 前视感知：每步观测喂投影器（自由度实时更新）
        if (frontier != null) {
            frontier.recordObs(obs);
        }
    }

    /**
     * 观测指纹（纯函数，供确定性单测锁定）。
     *
     * @param obs 环境观测文本
     * @return 十六进制 SHA-256（episode 域隔离）
     */
    public String fingerprintOf(final String obs) {
        String canonical = obs == null ? "" : obs.strip();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((episodeId + "|" + canonical)
                            .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 真源森林（审计/指标面——调用方可遍历分支与 contributions）。
     * 只读意图：勿 mid-run 调 beginRun() 清零——rail 持有的分支引用
     * 不随清零失效恢复，清零即需重建 rail（rail 与 episode 同生命周期）。
     *
     * @return 本 episode 的森林
     */
    public TraceForest forest() {
        return forest;
    }

    /**
     * 死胡同指纹集（审计面——pruneReason 等价物）。
     *
     * @return 已标记死胡同的指纹
     */
    public Set<String> deadendFingerprints() {
        Set<String> out = new LinkedHashSet<>();
        branchByFp.forEach((fp, b) -> {
            if (forest.signatureOf(b).filter(s ->
                    s.status() == BranchStatus.DEADEND).isPresent()) {
                out.add(fp);
            }
        });
        return out;
    }

    /**
     * 拒绝备忘累计（遥测——测量面，XM2 审计后补：归档无拒绝事件粒度）。
     *
     * @return 本 episode 发出的拒绝备忘数
     */
    public int rejectionCount() {
        return rejectionCount.get();
    }

    /**
     * 逃生舱放行累计（fail-open 击发率测量面——机制是否静默退化为 no-op）。
     *
     * @return MAX_REJECTIONS 耗尽后直通的次数
     */
    public int quotaExhaustCount() {
        return quotaExhaustCount.get();
    }

    /**
     * 改道遵从累计（B6 改道质量探针：被拒后改发不同动作的次数）。
     *
     * @return 遵从改道次数
     */
    public int redirectFollowCount() {
        return redirectFollowCount.get();
    }

    /**
     * 指纹进入计数（指标面——重访率计算用，从真源派生）。
     *
     * @return 指纹 → 进入次数
     */
    public Map<String, Integer> enterings() {
        Map<String, Integer> out = new HashMap<>();
        branchByFp.forEach((fp, b) -> out.put(fp, enteringsOf(fp)));
        return out;
    }

    private String currentFingerprint() {
        return forest.signatureOf(currentBranch)
                .map(s -> s.worldFingerprint()).orElse("");
    }

    private String priorResultOf(final String action) {
        String prefix = ACT_PREFIX + action + "|";
        return forest.signatureOf(currentBranch)
                .map(s -> s.contributions().stream()
                        .filter(c -> c.startsWith(prefix))
                        .map(c -> c.substring(prefix.length()))
                        .reduce((first, second) -> first).orElse(null))
                .orElse(null);
    }

    private int enteringsOf(final String fp) {
        String branch = branchByFp.get(fp);
        if (branch == null) {
            return 0;
        }
        return (int) forest.signatureOf(branch).stream()
                .flatMap(s -> s.contributions().stream())
                .filter(ENTER_NOTE::equals).count();
    }

    private void markDeadendIfThreshold(final String fp, final String branch) {
        if (enteringsOf(fp) >= DEADEND_ENTERINGS
                && forest.signatureOf(branch)
                        .filter(s -> s.status() == BranchStatus.ACTIVE).isPresent()) {
            forest.markBranch(branch, BranchStatus.DEADEND,
                    "重入 " + enteringsOf(fp) + " 次仍无进展——该世界状态"
                            + "被标记为死胡同");
        }
    }

    private void reject(final AgentCallbackContext ctx,
            final ToolCallInputs ti, final RejectContext rc) {
        // 改道备忘（hermes 事件触发 + agentscope HOW 指导 +
        // signature 检测/归因 + 任务上下文 + frontier 视图）：
        // ① 检测（什么被重复了、结果是什么）
        // ② 归因（第几次重复/是否死胡同）
        // ③ 指导（建议换策略——hermes "change strategy" 同构）
        // ④ 任务上下文（只在备忘中出现，正常流零注入——v5.2-G 实证
        //    always-on 注入帮 10 扰 10 净零；事件触发只帮不扰）
        StringBuilder msg = new StringBuilder("world-signature: ")
                .append("「").append(rc.action())
                .append("」在此状态已执行过，结果「")
                .append(rc.priorResult() == null ? "（无进展）" : rc.priorResult())
                .append("」。");
        if (!taskLine.isEmpty()) {
            msg.append("\n你的任务: ").append(taskLine);
        }
        if (frontier != null) {
            String view = frontier.memoView();
            if (!view.isEmpty()) {
                msg.append("\n").append(view);
            }
        }
        msg.append("\n建议: 换一个不同的动作或前往一个你还没去过的容器。");
        if (rc.deadend()) {
            msg.append("\n（此状态已重入 ").append(rc.enterings())
                    .append(" 次仍无进展——确认死胡同，必须换方向。）");
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(com.openjiuwen.agents.reactrails.loopforest.verification
                    .VetoRail.SKIP_TOOL_EXTRA_KEY, Boolean.TRUE);
        }
        ti.setToolResult(Map.of("rejected", true, "memo", msg.toString()));
        String callId = ti.getToolCall() != null
                ? (ToolCall.class.cast(ti.getToolCall())).getId() : null;
        ti.setToolMsg(new com.openjiuwen.core.foundation.llm.schema.ToolMessage(
                msg.toString(), callId, ti.getToolName()));
    }

    /** 拒绝上下文（MET.01 参数打包——原 6 参数减为 2+record）。 */
    record RejectContext(String action, String priorResult,
            boolean deadend, int enterings) {
    }

    private static boolean isRejectedOrError(final Object toolResult) {
        return toolResult instanceof Map<?, ?> m
                && (m.containsKey("rejected") || m.containsKey("error"));
    }

    private static String truncate(final String obs) {
        String s = obs == null ? "" : obs;
        return s.length() <= AUDIT_OBS_LIMIT ? s
                : s.substring(0, AUDIT_OBS_LIMIT);
    }

    private static String actionOf(final ToolCallInputs ti) {
        Object args = ti.getToolArgs();
        if (args instanceof Map<?, ?> m && m.get("action") != null) {
            return String.valueOf(m.get("action"));
        }
        return String.valueOf(args);
    }

    private static String obsOf(final Object toolResult) {
        if (toolResult instanceof Map<?, ?> m && m.get("obs") != null) {
            return String.valueOf(m.get("obs"));
        }
        return String.valueOf(toolResult);
    }
}