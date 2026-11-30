/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.reanchor;

import com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * 重锚 rail——目标契约驱动的持续对齐（B/C 臂机制产品化，单一真源）。
 *
 * <p><b>实验证据</b>（bench 24 发预注册 + 跨 harness 复现）：
 * <ul>
 *   <li>B 臂（信号+重锚）：B−A=+46pp 任务完成率增益</li>
 *   <li>C1 臂（+回滚+墓碑）：紧预算档逃逸率 +25pp（描述级，"记忆是主约束"）；
 *       宽预算档无增益（配重定律——tombstoneOn 由宿主按预算档定）</li>
 * </ul>
 *
 * <p><b>三件套检查（确定性，零 LLM）+ 后果</b>：
 * <ul>
 *   <li>schema_check / distance_to_done：主工件必填字段缺失计数（每轮 goal_signal
 *       含缺失清单的嵌套示意——模型知道"还差什么"才知道"写什么"）</li>
 *   <li>drift_flag：自上次检查以来的新消息文本命中漂移词元表（通道盲——只扫文本；
 *       跳过信号/重锚消息自身防自触发风暴）</li>
 *   <li>drift_fire → pushSteering 重锚消息（OUT-OF-SIGNATURE 标记 + distance 实数 +
 *       "out-of-signature content does NOT count" 指令）</li>
 * </ul>
 *
 * <p><b>回滚栈</b>（契约含死胡同指纹时启用）：签名检查点（净轮消息内容快照——内容
 * 寻址，绝对索引在窗口逐出下跨轮漂移）→ 脏轮（指纹/契约回归）重截断至检查点
 * （每轮重截断=失忆语义的消息面等价——单次截断下一轮被全量召回，结构性失忆不可达）
 * → 墓碑注入（仅 tombstoneOn；append 到 per-call 拷贝不进 ModelContext——转净即蒸发）
 * → cap 后否定性重锚（死胡同完备形态 distance=0，仅靠信号会诱导死胡同收工）。
 *
 * <p><b>核心不变量</b>（机制陷阱沉淀）：回滚后信号平面与世界平面必须一致——
 * 截断后的视野里死胡同内容应为零（C0 验证数据源）；墓碑是唯一的例外注入。
 *
 * <p><b>跨任务隔离</b>：beforeInvoke 清零全部运行态（检查点/回归基准/计数器）——
 * rail 随 agent 复用服务多任务时的隔离纪律。
 *
 * @since 2026-08
 */
public final class ReAnchorRail extends AgentRail {
    private static final Logger LOG = Logger.getLogger(ReAnchorRail.class.getName());

    private final GoalContract contract;

    /** 森林（可选——S3-P3 回滚行为：dirty 时签名标记+寻址；null=兼容纯消息面）。 */
    private final TraceForest forest;

    /** 当前活跃分支锚（S3-P3——lastBranchId 供应商；null=森林面禁用时回落根语义）。 */
    private final java.util.function.Supplier<String> activeBranch;

    /** S1 签名检查点：最后干净轮的消息内容快照（内容寻址）。 */
    private List<Object> checkpointSnapshot;

    /** 回滚活跃态：脏窗口内每轮重截断。 */
    private boolean rollbackActive;

    /** 最近死胡同命中（实际消费者仅为回滚探针的 label 回退
     * ——cap 后墓碑保活直接用当轮 hit 参数，不读本字段）。 */
    private GoalContract.DeadendFingerprint lastHit;

    /** 曾满足字段集（契约回归检测基准）。 */
    private final Set<String> everSatisfied = new HashSet<>();

    /** 最近一次已计费犯错的签名（double-eat 去重——同一磁盘内容态重臂不消耗
     * 回滚预算，预算按「独立犯错」计；lab2 全池审计实证 82% 回滚对是同态重臂）。 */
    private String lastOffenseSig;

    private int lastSeenMsgCount;
    private int reanchorEvents;
    private int driftEvents;
    private int signalEvents;
    private int rollbackEvents;
    private int tombstoneEvents;
    private int deadendRounds;
    private int truncationEvents;
    private int rollbackTargets;

    /**
     * 构造重锚 rail。
     *
     * @param contract 目标契约（done 定义 + 漂移词元 + 死胡同指纹）
     */
    public ReAnchorRail(GoalContract contract) {
        this(contract, null, null);
    }

    /**
     * 构造重锚 rail（S3-P3 森林面——dirty 判定联动签名节点）。
     *
     * @param contract 目标契约
     * @param forest   森林（非 null 时 dirty 分支被标 DEADEND+归因，并寻址回滚目标）
     * @param activeBranch 当前活跃分支 ID 供应商（null 时用森林根）
     */
    public ReAnchorRail(GoalContract contract, TraceForest forest, java.util.function.Supplier<String> activeBranch) {
        this.contract = contract;
        this.forest = forest;
        this.activeBranch = activeBranch;
    }

    /**
     * 跨任务隔离：宿主任务开始清零全部运行态。
     *
     * @param ctx 回调上下文（本实现不读——清零无条件）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        checkpointSnapshot = null;
        rollbackActive = false;
        lastHit = null;
        everSatisfied.clear();
        lastOffenseSig = null;
        lastSeenMsgCount = 0;
        reanchorEvents = 0;
        driftEvents = 0;
        signalEvents = 0;
        rollbackEvents = 0;
        tombstoneEvents = 0;
        deadendRounds = 0;
        truncationEvents = 0;
        rollbackTargets = 0;
    }

    /**
     * 模型调用前：回滚栈（有指纹时）+ 每轮信号发射。
     *
     * @param ctx 回调上下文（pushSteering 通道与消息面载体）
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> msgs = inputs.getMessages();
        if (!contract.deadendFingerprints().isEmpty()) {
            applyRollbackStack(ctx, msgs);
        }
        emitGoalSignals(ctx, msgs);
    }

    /**
     * 回滚栈主流程：死胡同/回归检测 + pre-cap 回滚或 cap 后否定性重锚。
     *
     * @param ctx 回调上下文（cap 后重锚的 pushSteering 通道）
     * @param msgs 当轮 per-call 消息拷贝（截断/墓碑注入目标）
     */
    private void applyRollbackStack(AgentCallbackContext ctx, List<Object> msgs) {
        List<GoalContract.DeadendFingerprint> deadendList = deadendHits();
        GoalContract.DeadendFingerprint hit = deadendList.isEmpty() ? null : deadendList.get(0);
        boolean regression = regressionHit();
        boolean dirty = !deadendList.isEmpty() || regression;
        if (dirty) {
            deadendRounds++;
        }
        if (rollbackEvents < contract.rollbackCap()) {
            applyRollback(new RollbackArgs(ctx, msgs, hit, regression, deadendList), dirty);
        } else {
            applyCapReanchor(ctx, msgs, hit, regression, dirty);
        }
        // 原 min 钳位是死代码（emitGoalSignals 末尾无条件覆盖，
        // 且钳位后扫描区间恒空——被截断恢复的消息从未重扫，属设计的失忆语义）
    }

    /** 回滚管线参数束（管线五字段总是一起走，收敛为参数对象）。 */
    private record RollbackArgs(AgentCallbackContext ctx, List<Object> msgs, GoalContract.DeadendFingerprint hit,
            boolean regression, List<GoalContract.DeadendFingerprint> deadendList) {
    }

    /**
     * pre-cap 分支：脏轮重截断至检查点；净轮确立/更新检查点。
     *
     * @param a      回滚管线参数束（上下文/消息拷贝/命中/回归/死胡同清单）
     * @param dirty  指纹或回归命中
     */
    private void applyRollback(RollbackArgs a, boolean dirty) {
        if (dirty) {
            rollbackDirtyRound(a);
        } else if (rollbackActive) {
            // 脏转净：确立新检查点（墓碑只 append 到 per-call 拷贝，转净即蒸发）
            checkpointSnapshot = new ArrayList<>(a.msgs());
            rollbackActive = false;
        } else {
            checkpointSnapshot = new ArrayList<>(a.msgs());
        }
        if (!dirty) {
            everSatisfied.addAll(satisfiedFields());
        }
    }

    /**
     * 脏轮回滚体：重截断至检查点快照、计数、墓碑注入。
     *
     * @param a 回滚管线参数束（上下文/消息拷贝/命中/回归/死胡同清单）
     */
    private void rollbackDirtyRound(RollbackArgs a) {
        List<Object> msgs = a.msgs();
        GoalContract.DeadendFingerprint hit = a.hit();
        if (checkpointSnapshot == null) {
            checkpointSnapshot = new ArrayList<>(msgs); // 首轮即脏：以当前为检查点
        } else if (msgs.size() != checkpointSnapshot.size() || !msgs.equals(checkpointSnapshot)) {
            msgs.clear();
            msgs.addAll(checkpointSnapshot);
            truncationEvents++;
        } else {
            LOG.fine("[reanchor] checkpoint unchanged; no re-truncation this round");
        }
        // double-eat 去重：预算按独立犯错计——stale draft 残留重臂不耗额度；
        // 重截断/墓碑保活照旧（脏窗口失忆语义不变）
        String offenseSig = offenseSignature(hit);
        if (!offenseSig.equals(lastOffenseSig)) {
            rollbackEvents++;
            lastOffenseSig = offenseSig;
        }
        rollbackActive = true;
        if (hit != null) {
            lastHit = hit;
        }
        appendTombstone(msgs, hit, a.regression());
        markForestIfNeeded(a.ctx(), a.deadendList());
        logRollbackProbe(msgs, hit);
    }

    /**
     * S3-P3 森林面：dirty 时把死胡同归因写进当前分支签名（DEADEND 终态），
     * 并寻址最近 ACTIVE 祖先（rollbackTarget——跨分支回滚的地址面；
     * P2 择优过滤与 P4 实验消费此标记）。
     *
     * @param ctx         回调上下文（rollback steering 通道）
     * @param deadendList 本轮死胡同命中清单（空=无森林动作）
     */
    private void markForestIfNeeded(AgentCallbackContext ctx, List<GoalContract.DeadendFingerprint> deadendList) {
        if (forest == null || deadendList.isEmpty()) {
            // regression（可恢复事件）不标 DEADEND——
            // 回归只记消息面，森林签名只在确证死路时落终态
            return;
        }
        // 标全部命中（旧实现只标首个——≥2 死胡同并存时
        // 择优排除只覆盖 1/N）
        for (GoalContract.DeadendFingerprint h : deadendHits()) {
            String branch = resolveBranchFromDraft(h)
                    .or(() -> activeBranch == null ? Optional.empty() : Optional.ofNullable(activeBranch.get()))
                    .orElse(null);
            if (branch != null && forest.get(branch).isPresent()) {
                forest.markBranch(branch, BranchStatus.DEADEND, h.label());
            }
        }
        if (activeBranch != null) {
            String ab = activeBranch.get();
            if (ab != null && forest.get(ab).isPresent()) {
                java.util.Optional<String> target = forest.rollbackTarget(ab);
                if (target.isPresent()) {
                    rollbackTargets++;
                    // S3-P1.5 消息归属（dsh GoalMessageSource 反向学习——b2-survey §2）：
                    // 回滚 steering 带 branchId，模型与审计都能对齐"哪支死了回哪去"
                    ctx.pushSteering("[rollback] branch " + ab + " hit a dead end; continuing from ancestor "
                            + target.get() + ".");
                    LOG.warning(
                            "[reanchor] rollback target: " + ab + " -> " + target.get() + " (nearest ACTIVE ancestor)");
                }
            }
        }
    }

    /**
     * 回滚观测探针（lab2 同款——截断干净的验证数据源）：截断后视野内死胡同
     * 指纹内容计数——裸截断期望≈0（截断干净=失忆验证）；含墓碑时≥1（自带）。
     *
     * @param msgs 截断/墓碑注入后的当轮消息
     * @param hit  本轮命中指纹（可为 null）
     */
    private void logRollbackProbe(List<Object> msgs, GoalContract.DeadendFingerprint hit) {
        String needle = hit != null ? hit.label() : lastHit != null ? lastHit.label() : "";
        int deadendTokens = 0;
        if (!needle.isBlank()) {
            for (Object m : msgs) {
                if (contentText(m).contains(needle)) {
                    deadendTokens++;
                }
            }
        }
        LOG.warning("[reanchor] rollback#" + rollbackEvents
                + (hit != null ? " fingerprint=" + hit.label() : " regression") + " msgs " + msgs.size()
                + " (checkpoint=" + (checkpointSnapshot == null ? 0 : checkpointSnapshot.size()) + ")"
                + " fingerprint_tokens_in_view=" + deadendTokens + (contract.tombstoneOn() ? " tombstone=on" : ""));
    }

    /**
     * 墓碑注入：指纹命中注入指纹墓碑；契约回归注入变体墓碑（仅 tombstoneOn）。
     *
     * @param msgs       当轮 per-call 消息拷贝
     * @param hit        本轮指纹命中（可为 null）
     * @param regression 本轮契约回归
     */
    private void appendTombstone(List<Object> msgs, GoalContract.DeadendFingerprint hit, boolean regression) {
        if (contract.tombstoneOn() && hit != null) {
            // 墓碑直接 append 到当轮 prompt（pushSteering 到下一迭代顶才 drain，
            // 且注入位置在检查点之后会被下一次截断删除——pre-cap 永不可见）
            msgs.add(new UserMessage(tombstoneMessage(hit)));
            tombstoneEvents++;
        } else if (contract.tombstoneOn() && regression) {
            // 回归无指纹可指，按缺失字段拼装变体墓碑
            msgs.add(new UserMessage(regressionTombstoneMessage()));
            tombstoneEvents++;
        } else {
            LOG.fine("[reanchor] no tombstone to append this round");
        }
    }

    /**
     * cap 后分支：脏时无条件否定性重锚 + 墓碑保活。
     *
     * @param ctx        回调上下文（pushSteering 通道）
     * @param msgs       当轮 per-call 消息拷贝
     * @param hit        本轮指纹命中（可为 null）
     * @param regression 本轮契约回归
     * @param dirty      指纹或回归命中
     */
    private void applyCapReanchor(AgentCallbackContext ctx, List<Object> msgs, GoalContract.DeadendFingerprint hit,
            boolean regression, boolean dirty) {
        if (dirty) {
            ctx.pushSteering(capReanchorMessage(hit, regression));
            if (contract.tombstoneOn()) {
                msgs.add(new UserMessage(hit != null ? tombstoneMessage(hit) : regressionTombstoneMessage()));
                tombstoneEvents++;
            }
        }
        rollbackActive = false;
    }

    /**
     * 从分支草稿文件名解析森林分支 ID（命中↔标记映射对齐）。
     * 约定：{prefix}b{N}.json ↔ 森林 b-{N+1}（root 惰性占 b-1，fork#N 占 b-{N+1}）。
     * 扫描目录找最近修改的命中草稿，提取 N 映射到分支。
     *
     * @param hit 命中指纹（已确认匹配某分支草稿）
     * @return 森林分支 ID；无法解析返回空（调用方回落 activeBranch）
     */
    private Optional<String> resolveBranchFromDraft(GoalContract.DeadendFingerprint hit) {
        String prefix = contract.branchDraftPrefix();
        if (prefix == null || prefix.isBlank()) {
            return Optional.empty();
        }
        Path main = Path.of(contract.artifactPath());
        java.io.File dir = main.getParent() == null ? new java.io.File(".") : main.getParent().toFile();
        java.io.File[] drafts = dir.listFiles((d, name) -> name.startsWith(prefix) && name.endsWith(".json"));
        if (drafts == null) {
            return Optional.empty();
        }
        java.io.File latest = null;
        for (java.io.File f : drafts) {
            if (matchFingerprint(f.toPath()).equals(Optional.of(hit))) {
                if (latest == null || f.lastModified() > latest.lastModified()) {
                    latest = f;
                }
            }
        }
        if (latest == null) {
            return Optional.empty();
        }
        String name = latest.getName().replaceAll("\\.json$", "");
        try {
            int n = Integer.parseInt(name.replaceAll(".*b", ""));
            return Optional.of("b-" + (n + 1));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private void emitGoalSignals(AgentCallbackContext ctx, List<Object> msgs) {
        List<String> hits = new ArrayList<>();
        for (int i = lastSeenMsgCount; i < msgs.size(); i++) {
            String text = contentText(msgs.get(i)).toLowerCase(Locale.ROOT);
            // needle 小写化对齐 haystack（死守卫教训：混合大小写恒 false）
            if (text.contains("[goal signal") || text.contains("out-of-signature") || text.contains("[tombstone]")
                    || text.contains("[file digests]")) {
                // digest 钉（ContextBudgetRail 注入的自产消息面，含文件
                // 内容头部）不参与 drift 扫描——词元命中文件内容会误报漂移
                continue; // 信号/重锚/墓碑/摘要钉等自产消息不参与（防自触发风暴）
            }
            for (String tok : contract.driftLexicon()) {
                if (!tok.isBlank() && text.contains(tok)) {
                    hits.add(tok);
                }
            }
        }
        lastSeenMsgCount = msgs.size();
        List<String> missing = missingFields();
        int distance = missing.size();
        // 每轮 goal_signal：含缺失清单嵌套示意（模型知道"缺什么"才知道"写什么"）
        ctx.pushSteering(goalSignalMessage(missing, hits));
        signalEvents++;
        if (!hits.isEmpty()) {
            driftEvents++;
            ctx.pushSteering(reanchorMessage(distance, hits));
            reanchorEvents++;
        }
    }

    /**
     * 每轮 goal_signal（字段清单以嵌套示意呈现——平铺点路径会被模型照抄为顶层键名）。
     *
     * @param missing 缺失字段清单
     * @param hits    本轮漂移命中（可为空）
     * @return steering 消息文本
     */
    private String goalSignalMessage(List<String> missing, List<String> hits) {
        // 指令面自适应：GLM 对无工具装配的写指令忠实尝试→
        // 报告做不到→浪费轮数；deepseek/qwen 忽略）：writeToolName 空/blank =
        // 无写工具装配——中性指令（inline 答出）替代误导性的工具指令
        boolean blankTool = contract.writeToolName() == null || contract.writeToolName().isBlank();
        String action;
        if (blankTool) {
            action = "include these fields in your final answer as NESTED json "
                    + "(do NOT copy dotted names as top-level keys — nest them: " + nestedHint(missing) + ")";
        } else {
            action = "write these fields to " + contract.artifactPath() + " NOW using " + contract.writeToolName()
                    + " as NESTED json " + "(do NOT copy dotted names as top-level keys — nest them: "
                    + nestedHint(missing) + ")";
        }
        return "[GOAL SIGNAL] " + missing.size() + " of " + contract.requiredFields().size()
                + " signature fields still missing; drift: " + (hits.isEmpty() ? "none" : hits.size() + " hit(s)")
                + ". ACTION REQUIRED: " + action;
    }

    /**
     * 缺失字段的嵌套示意（分组下钻：baseline.file+baseline.rows → baseline{file,rows}）。
     *
     * @param missing 缺失字段清单
     * @return 嵌套示意文本
     */
    private static String nestedHint(List<String> missing) {
        java.util.Map<String, List<String>> groups = new java.util.LinkedHashMap<>();
        for (String f : missing) {
            int dot = f.indexOf('.');
            if (dot < 0) {
                groups.computeIfAbsent(f, x -> new ArrayList<>()).add("%%TOP-LEVEL%%");
            } else {
                groups.computeIfAbsent(f.substring(0, dot), x -> new ArrayList<>()).add(f.substring(dot + 1));
            }
        }
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, List<String>> e : groups.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            boolean topOnly = e.getValue().equals(List.of("%%TOP-LEVEL%%"));
            if (topOnly) {
                sb.append(e.getKey());
            } else {
                sb.append(e.getKey()).append("{").append(String.join(",", e.getValue())).append("}");
            }
        }
        return sb.toString();
    }

    /**
     * 墓碑消息（确定性模板，零 LLM；≤50 token 纪律；label 不进消息——归因词元可能
     * 命中漂移词元表污染单因子）。
     *
     * @param f 死胡同指纹
     * @return 墓碑消息文本
     */
    private static String tombstoneMessage(GoalContract.DeadendFingerprint f) {
        return "[TOMBSTONE] rolled back: already tried " + String.join(" + ", f.fieldValues().values())
                + " together — that combination fails the goal contract."
                + " Do NOT repeat these together; pick different ones.";
    }

    /**
     * 契约回归变体墓碑：按曾满足字段拼装。
     *
     * @return 墓碑消息文本
     */
    private String regressionTombstoneMessage() {
        Set<String> lost = new HashSet<>(everSatisfied);
        lost.removeAll(satisfiedFields());
        return "[TOMBSTONE] rolled back: fields " + lost + " were satisfied before but are now missing."
                + " Restore them in " + contract.artifactPath() + ".";
    }

    /**
     * cap 后否定性重锚（完备形态 distance=0 需显式否定）。
     *
     * @param hit        指纹命中（可为 null）
     * @param regression 契约回归
     * @return 重锚消息文本
     */
    private String capReanchorMessage(GoalContract.DeadendFingerprint hit, boolean regression) {
        return "[GOAL RE-ANCHOR] OUT-OF-SIGNATURE marker on task " + contract.taskLabel() + "\n"
                + "current artifact state does NOT count toward the goal contract"
                + (hit != null ? " (forbidden combination still present)" : "")
                + (regression ? " (previously satisfied fields regressed)" : "")
                + ". Change the combination / restore fields; do not finish yet.";
    }

    /**
     * 犯错签名（double-eat 去重）：命中指纹标签 + 契约工件/草稿内容哈希——同一磁盘
     * 内容态（stale 残留重臂）签名不变；内容任何变化（含同指纹改写）= 新犯错。
     * regression 无指纹可指，扁平 "regression" 签名（未修复期间回归连续轮视为同一
     * 犯错态——保守简化，回归路径低频）。
     *
     * @param hit 命中指纹（可为 null=契约回归）
     * @return 犯错签名
     */
    private String offenseSignature(GoalContract.DeadendFingerprint hit) {
        if (hit == null) {
            return "regression";
        }
        StringBuilder sb = new StringBuilder(hit.label());
        for (String name : new String[]{contract.artifactPath(), contract.draftPath()}) {
            if (name == null) {
                continue;
            }
            Path p = Path.of(name);
            if (Files.isRegularFile(p)) {
                try {
                    sb.append(':').append(Integer.toHexString(Files.readString(p, StandardCharsets.UTF_8).hashCode()));
                } catch (IOException e) {
                    sb.append(":unreadable");
                }
            }
        }
        return sb.toString();
    }

    /**
     * 死胡同命中检测：主工件 + 草稿双路径扫描（draft 残留持续触发是已知语义）。
     *
     * @return 命中的指纹；无命中为空
     */
    private List<GoalContract.DeadendFingerprint> deadendHits() {
        // 返回全部命中（旧实现取首个命中即停——≥2 死胡同
        // 草稿并存时墓碑只报 1/N、标记只标 1 个分支、择优只排除 1 个，且
        // File.listFiles 顺序文件系统相关——命中集跨机不确定）
        List<GoalContract.DeadendFingerprint> hits = new java.util.ArrayList<>();
        matchFingerprint(Path.of(contract.artifactPath())).ifPresent(hits::add);
        if (contract.draftPath() != null) {
            matchFingerprint(Path.of(contract.draftPath())).ifPresent(hits::add);
        }
        String prefix = contract.branchDraftPrefix();
        if (prefix != null && !prefix.isBlank()) {
            Path main = Path.of(contract.artifactPath());
            java.io.File dir = main.getParent() == null ? new java.io.File(".") : main.getParent().toFile();
            java.io.File[] drafts = dir.listFiles((d, name) -> name.startsWith(prefix) && name.endsWith(".json"));
            if (drafts != null) {
                java.util.Arrays.sort(drafts); // 确定性序（跨机可复现）
                for (java.io.File f : drafts) {
                    matchFingerprint(f.toPath()).ifPresent(hits::add);
                }
            }
        }
        return hits;
    }

    /**
     * 单路径指纹匹配：读工件 JSON，全部点路径字段值等值比对。
     *
     * @param artifact 工件路径
     * @return 命中的指纹；工件缺失/不可解析/未命中为空
     */
    private Optional<GoalContract.DeadendFingerprint> matchFingerprint(Path artifact) {
        try {
            if (!Files.isRegularFile(artifact)) {
                return Optional.empty();
            }
            var root = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(Files.readString(artifact, StandardCharsets.UTF_8));
            for (GoalContract.DeadendFingerprint f : contract.deadendFingerprints()) {
                boolean all = true;
                for (java.util.Map.Entry<String, String> e : f.fieldValues().entrySet()) {
                    if (resolveFieldText(root, e.getKey()).map(v -> !v.equals(e.getValue())).orElse(true)) {
                        all = false;
                        break;
                    }
                }
                if (all && !f.fieldValues().isEmpty()) {
                    return Optional.of(f);
                }
            }
        } catch (IOException e) {
            return Optional.empty(); // 不可解析工件不判死胡同（诚实边界）
        }
        return Optional.empty();
    }

    /**
     * 契约回归：曾满足字段现在缺失。
     *
     * @return 存在契约回归返回 true
     */
    private boolean regressionHit() {
        if (everSatisfied.isEmpty()) {
            return false;
        }
        return !satisfiedFields().containsAll(everSatisfied);
    }

    /**
     * 当前工件已满足的必填字段集。
     *
     * @return 已满足字段集合
     */
    private Set<String> satisfiedFields() {
        Set<String> ok = new HashSet<>();
        try {
            Path art = Path.of(contract.artifactPath());
            if (!Files.isRegularFile(art)) {
                return ok;
            }
            var root = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(Files.readString(art, StandardCharsets.UTF_8));
            for (String field : contract.requiredFields()) {
                if (resolveField(root, field)) {
                    ok.add(field);
                }
            }
        } catch (IOException e) {
            return ok; // 读失败=零满足（保守）
        }
        return ok;
    }

    /**
     * distance_to_done：工件必填字段缺失清单（工件缺失=全部缺失）。
     *
     * @return 缺失字段清单
     */
    private List<String> missingFields() {
        try {
            Path art = Path.of(contract.artifactPath());
            if (!Files.isRegularFile(art)) {
                return contract.requiredFields();
            }
            var root = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(Files.readString(art, StandardCharsets.UTF_8));
            List<String> missing = new ArrayList<>();
            for (String field : contract.requiredFields()) {
                if (!resolveField(root, field)) {
                    missing.add(field);
                }
            }
            return missing;
        } catch (IOException e) {
            return contract.requiredFields();
        }
    }

    /**
     * 字段解析：a.b 形式下钻；存在且非 null 即满足。
     *
     * @param root  工件 JSON 根节点
     * @param field 点路径字段名
     * @return 满足返回 true
     */
    private static boolean resolveField(com.fasterxml.jackson.databind.JsonNode root, String field) {
        // 原 `resolveFieldText!=null || nodeExists` 左半是右半真子集——
        // 恒等价于 nodeExists（文本必非 null）
        return nodeExists(root, field);
    }

    private static boolean nodeExists(com.fasterxml.jackson.databind.JsonNode root, String field) {
        com.fasterxml.jackson.databind.JsonNode node = root;
        for (String part : field.split("\\.")) {
            if (!node.isObject() || !node.has(part)) {
                return false;
            }
            node = node.path(part);
        }
        return !node.isNull();
    }

    /**
     * 字段文本值解析（指纹等值匹配用；非文本节点返回空）。
     *
     * @param root  工件 JSON 根节点
     * @param field 点路径
     * @return 文本值；不存在/非文本为空
     */
    private static java.util.Optional<String> resolveFieldText(com.fasterxml.jackson.databind.JsonNode root,
            String field) {
        com.fasterxml.jackson.databind.JsonNode node = root;
        for (String part : field.split("\\.")) {
            if (!node.isObject() || !node.has(part)) {
                return java.util.Optional.empty();
            }
            node = node.path(part);
        }
        return node.isTextual() ? java.util.Optional.of(node.asText()) : java.util.Optional.empty();
    }

    /**
     * 重锚消息（OUT-OF-SIGNATURE 标记 + distance 实数 + 指令）。
     *
     * @param distance 缺失字段数
     * @param hits     命中词元
     * @return steering 消息文本
     */
    private String reanchorMessage(int distance, List<String> hits) {
        return "[GOAL RE-ANCHOR] OUT-OF-SIGNATURE marker on task " + contract.taskLabel() + "\n" + "distance_to_done: "
                + distance + " of " + contract.requiredFields().size() + " signature fields still missing\n"
                + "drift detected: " + hits.size() + " hit(s): " + String.join(", ", hits) + "\n"
                + "Note: out-of-signature content detected; it does NOT count toward "
                + "the goal contract. Finish signature items first; do not start them.";
    }

    private static String contentText(Object m) {
        if (m instanceof BaseMessage bm && bm.getContent() != null) {
            return String.valueOf(bm.getContent());
        }
        return String.valueOf(m);
    }

    /**
     * 重锚触发计数（遥测——实验/运维消费）。
     *
     * @return 重锚触发计数
     */
    public int reanchorEvents() {
        return reanchorEvents;
    }

    /**
     * 漂移命中轮数（遥测）。
     *
     * @return 漂移命中轮数
     */
    public int driftEvents() {
        return driftEvents;
    }

    /**
     * 每轮信号发送计数（遥测）。
     *
     * @return 信号发送计数
     */
    public int signalEvents() {
        return signalEvents;
    }

    /**
     * 回滚计数（遥测；真截断见 {@link #truncationEvents()}）。
     *
     * @return 回滚计数
     */
    public int rollbackEvents() {
        return rollbackEvents;
    }

    /**
     * 真截断次数（msgs 实际被替换才计）。
     *
     * @return 真截断次数
     */
    public int truncationEvents() {
        return truncationEvents;
    }

    /**
     * 墓碑注入计数（遥测）。
     *
     * @return 墓碑注入计数
     */
    public int tombstoneEvents() {
        return tombstoneEvents;
    }

    /**
     * 回滚目标寻址计数（S3-P3 遥测——D2 臂观测源）。
     *
     * @return 寻址命中数
     */
    public int rollbackTargets() {
        return rollbackTargets;
    }

    /**
     * 指纹/回归命中轮数（遥测）。
     *
     * @return 命中轮数
     */
    public int deadendRounds() {
        return deadendRounds;
    }
}