/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.observability;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轨迹森林——graph-loop 树结构轨迹的存储与导航。
 *
 * <p>管理一组 {@link BranchedTrace}，提供：
 * <ul>
 *   <li>{@link #addRoot} / {@link #addFork}——添加根分支或子分支</li>
 *   <li>{@link #childrenOf}——获取某分支的全部直接子分支</li>
 *   <li>{@link #pathToRoot}——从某分支回溯到根的路径（回滚用）</li>
 *   <li>{@link #depth}——分支深度（根=0）</li>
 *   <li>{@link #size}——森林中的分支总数</li>
 * </ul>
 *
 * <p><b>并发边界</b>：宿主 join 保证的是<b>观测序</b>串行；
 * agent-core 对单轮多 tool_calls 并行派发到共享池——并发写者在当前装配即可达。
 * 签名面三个写方法（{@link #markBranch}/{@link #recordContribution}/
 * {@link #recordWorldFingerprint}）以 {@code compute} 单键原子化——同分支
 * 并发写不丢更新；跨键复合不变式（如同键存在性检查与 {@link #beginRun}
 * 清零的时序）仍由装配层保证（见 beginRun 前置条件）。
 * <p><b>三平面寻址（S3-P1.5，b2-signature-survey 跃迁①）</b>——dsh/langgraph 同构：
 * <ul>
 *   <li>内容地址：{@code BranchSignature.worldFingerprint}——同一性匹配（deadend
 *       认形）专责；行业用版本地址，内容地址是我们的需求驱动差异</li>
 *   <li>拓扑地址：{@code parentBranchId} 父链——祖先进阶（rollbackTarget）</li>
 *   <li>序列地址：{@code nextBranchId()} 的 b-N 单调计数——排序/增量
 *       （单调计数，逐出安全）</li>
 * </ul>
 *
 * 本体逐操作线程安全（CHM + 同步子列表 + record 不可变；签名面写方法单键原子）；
 * 分支一旦添加不可修改。
 *
 * <p><b>Honest boundary</b>：
 * <ul>
 *   <li>本类不做回滚执行（只提供寻址）——回滚的「重放」属于执行层</li>
 *   <li>不做分叉择优评估（ConvergenceEvaluator SPI 由 agent 装配持有、
 *       消费 ForkOrchestrator.allResults——自动收敛门控 ConvergenceRail 已删 ba96e1f0）</li>
 *   <li>不管理分支生命周期（active/converged/abandoned）——第一版最小化</li>
 * </ul>
 *
 * @since 2026-08
 */
public final class TraceForest {
    /** 分支存储：branchId → BranchedTrace。 */
    private final Map<String, BranchedTrace> branches = new ConcurrentHashMap<>();

    /** 子分支索引：parentBranchId → 直接子分支 ID 列表（导航加速）。 */
    private final Map<String, List<String>> childrenIndex = new ConcurrentHashMap<>();

    /** 分支 ID 序列生成器（简单递增，保证唯一性）。 */
    private final AtomicLong idSeq = new AtomicLong(0);

    /** 签名旁路表：branchId → BranchSignature（运营态——不动 BranchedTrace 拓扑不可变性）。 */
    private final Map<String, BranchSignature> signatures = new ConcurrentHashMap<>();

    /**
     * 生成下一个分支 ID。
     *
     * @return 格式为 "b-{seq}" 的唯一分支 ID
     */
    public String nextBranchId() {
        return "b-" + idSeq.incrementAndGet();
    }

    /**
     * 添加根分支（无父）。
     *
     * @param trace 根分支的执行轨迹
     * @return 添加的 BranchedTrace（含分配的 branchId）
     */
    public BranchedTrace addRoot(LoopForestTrace trace) {
        String id = nextBranchId();
        BranchedTrace bt = new BranchedTrace(BranchAddress.root(id), trace);
        branches.put(id, bt);
        return bt;
    }

    /**
     * 添加子分支（指定父分支与分叉点）。
     *
     * @param parentBranchId 父分支 ID（必须已存在）
     * @param forkPhaseIndex 父 trace 中的分叉 Phase 索引
     * @param trace 子分支的执行轨迹
     * @return 添加的 BranchedTrace
     * @throws IllegalArgumentException 如果父分支不存在
     */
    public BranchedTrace addFork(String parentBranchId, int forkPhaseIndex, LoopForestTrace trace) {
        if (!branches.containsKey(parentBranchId)) {
            throw new IllegalArgumentException("parent branch not found: " + parentBranchId);
        }
        String id = nextBranchId();
        BranchedTrace bt = new BranchedTrace(BranchAddress.fork(id, parentBranchId, forkPhaseIndex), trace);
        branches.put(id, bt);
        childrenIndex.computeIfAbsent(parentBranchId, k -> Collections.synchronizedList(new ArrayList<>())).add(id);
        return bt;
    }

    /**
     * 获取指定分支。
     *
     * @param branchId 分支 ID
     * @return 分支轨迹；不存在返回 empty
     */
    public Optional<BranchedTrace> get(String branchId) {
        return Optional.ofNullable(branches.get(branchId));
    }

    /**
     * 获取某分支的全部直接子分支。
     *
     * @param branchId 父分支 ID
     * @return 直接子分支列表（可能为空）
     */
    public List<BranchedTrace> childrenOf(String branchId) {
        List<String> ids = childrenIndex.get(branchId);
        if (ids == null) {
            return List.of();
        }
        // 迭代期防御（honest boundary 治本）：value 是 synchronizedList——规范要求
        // 迭代方持 monitor，否则并发 addFork 抛 CME。锁内拷贝出快照再组装。
        final List<String> childIds;
        synchronized (ids) {
            childIds = new ArrayList<>(ids);
        }
        List<BranchedTrace> result = new ArrayList<>(childIds.size());
        for (String id : childIds) {
            BranchedTrace bt = branches.get(id);
            if (bt != null) {
                result.add(bt);
            }
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * 从某分支回溯到根的路径（含自身，不含根——回滚寻址用）。
     *
     * <p>路径顺序：从当前分支到根方向的依次父链。
     * 例：root → A → B → C，则 pathToRoot("C") = [C, B, A]。
     *
     * @param branchId 起始分支 ID
     * @return 从起始分支到根方向的父链（不含根）；根自身返回空列表
     */
    public List<BranchedTrace> pathToRoot(String branchId) {
        List<BranchedTrace> path = new ArrayList<>();
        String current = branchId;
        while (current != null) {
            BranchedTrace bt = branches.get(current);
            if (bt == null) {
                break;
            }
            if (!bt.address().isRoot()) {
                path.add(bt);
            }
            current = bt.address().parentBranchId();
        }
        return Collections.unmodifiableList(path);
    }

    /**
     * 获取某分支的深度（根=0，子=父+1）。
     *
     * @param branchId 分支 ID
     * @return 深度；不存在返回 -1
     */
    public int depth(String branchId) {
        int d = 0;
        String current = branchId;
        while (current != null) {
            BranchedTrace bt = branches.get(current);
            if (bt == null) {
                return -1;
            }
            if (bt.address().isRoot()) {
                return d;
            }
            d++;
            current = bt.address().parentBranchId();
        }
        return d;
    }

    /**
     * 全部根分支（pathToRoot 为空者——多根场景逐个返回；ForkOrchestrator 单根）。
     *
     * @return 根分支列表（无根返回空）
     */
    public List<BranchedTrace> roots() {
        return branches.values().stream().filter(bt -> bt.address().isRoot())
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * 森林中的分支总数。
     *
     * @return 分支数
     */
    public int size() {
        return branches.size();
    }

    /**
     * 森林是否为空。
     *
     * @return true 如果无任何分支
     */
    public boolean isEmpty() {
        return branches.isEmpty();
    }

    /**
     * 跨任务隔离：新 run 开始——清空全部分支与索引。
     *
     * <p>语义：一次宿主任务 = 一棵独立森林。task-A 的分支不出现在 task-B 的
     * pathToRoot/childrenOf 导航里。
     *
     * <p><b>idSeq 保留递增不重置</b>（有意）：跨任务的 branchId 全局唯一
     * （task-A 的 b-1 与 task-B 的 b-1 不可混淆——日志/审计按 ID 区分 run）。
     *
     * <p><b>前置条件</b>：清空是跨 map 的非原子操作——调用方须保证此刻无在途
     * 写者（宿主每轮 join 全部 tool future 后才进入下一任务，标准装配满足；
     * 自管线程调用者自负责）。rail/编排器持有的分支引用不随清零失效恢复——
     * 须与各自生命周期协议同钩清零（见 RunLifecycleRail）。
     */
    public void beginRun() {
        branches.clear();
        childrenIndex.clear();
        signatures.clear();
    }

    // ═══ S3 签名节点（分支贡献记账面）═══

    /**
     * 标记分支状态转移（DEADEND/PRUNED/CONVERGED/ROLLED_BACK 归因写入口）。
     *
     * @param branchId 分支 ID（须已存在）
     * @param status 新状态
     * @param reason 归因（死胡同指纹标签/契约回归/预算等；可为 null）
     * @throws IllegalArgumentException 分支不存在
     */
    public void markBranch(String branchId, BranchStatus status, String reason) {
        signatures.compute(branchId, (id, current) -> {
            requireBranchExists(id);
            BranchSignature base = current != null
                    ? current
                    : new BranchSignature(BranchSignature.UNKNOWN_FINGERPRINT,
                            BranchStatus.ACTIVE, null, List.of());
            return base.withStatus(status, reason);
        });
    }

    /**
     * 记录分支贡献（追加式——择优/审计的 BranchOutcome 第一列）。
     *
     * @param branchId 分支 ID（须已存在）
     * @param contribution 贡献条目（已验证字段/证据描述）
     * @throws IllegalArgumentException 分支不存在
     */
    public void recordContribution(String branchId, String contribution) {
        signatures.compute(branchId, (id, current) -> {
            requireBranchExists(id);
            BranchSignature base = current != null
                    ? current
                    : new BranchSignature(BranchSignature.UNKNOWN_FINGERPRINT,
                            BranchStatus.ACTIVE, null, List.of());
            return base.withContribution(contribution);
        });
    }

    /**
     * 分支存在性守卫（compute 内调用——对 beginRun 清零收窄 TOCTOU 窗口）。
     *
     * @param branchId 分支 ID
     * @throws IllegalArgumentException 分支不存在（映射不变，异常传播）
     */
    private void requireBranchExists(String branchId) {
        if (!branches.containsKey(branchId)) {
            throw new IllegalArgumentException("branch not found: " + branchId);
        }
    }

    /**
     * 查询分支签名。
     *
     * @param branchId 分支 ID
     * @return 签名；未标记为 empty
     */
    public java.util.Optional<BranchSignature> signatureOf(String branchId) {
        return Optional.ofNullable(signatures.get(branchId));
    }

    /**
     * 按世界指纹查 DEADEND 分支（signature 生产化核心查询——金融合规
     * benchmark 牵引）：新方向到达某世界状态时，识别该状态是否为已
     * 标记的死胡同（时间/空间双去重：同一状态不同时间、不同分支同一
     * 状态均可命中）。
     *
     * @param worldFingerprint 世界状态指纹（非空）
     * @return 匹配的 DEADEND 分支 ID（多命中取字典序最小——跨机确定；无匹配为 empty）
     */
    public java.util.Optional<String> deadendByFingerprint(String worldFingerprint) {
        java.util.Objects.requireNonNull(worldFingerprint, "worldFingerprint");
        // CHM 无序——跨机确定性：branchId 字典序最小者优先
        // （旧版"首个命中"在 ≥2 匹配时跨机结果不同）
        return signatures.entrySet().stream()
                .filter(e -> e.getValue().status() == BranchStatus.DEADEND
                        && worldFingerprint.equals(e.getValue().worldFingerprint()))
                .map(java.util.Map.Entry::getKey)
                .min(String::compareTo);
    }

    /**
     * 全部死胡同分支（DEADEND 态——择优时避选/审计消费）。
     *
     * @return 死胡同分支列表
     */
    public List<BranchedTrace> deadends() {
        return branches.values().stream().filter(bt -> isStatus(bt.address().branchId(), BranchStatus.DEADEND))
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * 回滚计划（S3-P1.5，b2-signature-survey §6-4）：目标分支 + 其世界指纹。
     *
     * <p>世界面恢复的寻址载荷（P3 消费）：恢复执行时按指纹做漂移检测
     * （恢复前漂移检测——备份 vs 当前比对后才恢复；
     * ACRFence 不变量：只回滚信号面不清工件=假回滚）。
     *
     * @param branchId        目标分支
     * @param worldFingerprint 目标分支世界指纹（null=未记录——P3 视为需全量重建）
     */
    public record RollbackPlan(String branchId, String worldFingerprint) {
    }

    /**
     * 记录分支世界指纹（S3-P2/P3 接线位——探针 B 后由分支 draft 内容 hash 写入；
     * b2-survey §6-1：内容地址面专责 deadend 同一性匹配）。
     *
     * @param branchId 分支（须已存在）
     * @param worldFingerprint 世界指纹（null 拒收——UNKNOWN 语义不该被显式写入）
     * @throws IllegalArgumentException 分支不存在
     */
    public void recordWorldFingerprint(String branchId, String worldFingerprint) {
        java.util.Objects.requireNonNull(worldFingerprint, "worldFingerprint");
        signatures.compute(branchId, (id, current) -> {
            requireBranchExists(id);
            return current == null
                    ? new BranchSignature(worldFingerprint,
                            BranchStatus.ACTIVE, null, List.of())
                    : new BranchSignature(worldFingerprint, current.status(),
                            current.pruneReason(), current.contributions());
        });
    }

    /**
     * 回滚计划（rollbackTarget 的世界面载荷版）。
     *
     * @param fromBranchId 起始分支
     * @return 目标分支 + 世界指纹；无目标为 empty
     */
    public Optional<RollbackPlan> rollbackPlan(String fromBranchId) {
        return rollbackTarget(fromBranchId).map(id -> new RollbackPlan(id,
                signatures.containsKey(id)
                        ? signatures.get(id).worldFingerprint()
                        : BranchSignature.UNKNOWN_FINGERPRINT));
    }

    /**
     * 回滚寻址：从指定分支沿父链找最近的 ACTIVE 祖先（含自身——自身 ACTIVE 即目标）。
     *
     * <p>S3 跨分支回滚的寻址面：子分支失败时回滚到分叉点而非全局清零。
     *
     * @param fromBranchId 起始分支 ID（死胡同分支）
     * @return 最近 ACTIVE 祖先 ID（含自身）；全链无 ACTIVE 返回空
     */
    public Optional<String> rollbackTarget(String fromBranchId) {
        String current = fromBranchId;
        while (current != null) {
            BranchedTrace bt = branches.get(current);
            if (bt == null) {
                return Optional.empty();
            }
            if (isStatus(current, BranchStatus.ACTIVE) || !signatures.containsKey(current)) {
                return Optional.of(current); // 未标记=默认活跃（P1 建分支未标记者视为 ACTIVE）
            }
            current = bt.address().parentBranchId();
        }
        return Optional.empty();
    }

    private boolean isStatus(String branchId, BranchStatus status) {
        BranchSignature sig = signatures.get(branchId);
        return sig != null && sig.status() == status;
    }
}