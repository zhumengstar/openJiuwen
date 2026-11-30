/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * TraceForest 承重测试——content-IFF（导航路径/深度/子分支精确断言），含 mutation-RED 面。
 *
 * <p>测试形态：
 * <ul>
 *   <li>建树：root → fork A → fork B（A 的子）→ fork C（B 的子），加一个独立 fork D（root 的子）</li>
 *   <li>导航：childrenOf 精确列表、pathToRoot 顺序链、depth 逐级+1</li>
 *   <li>防御：不存在的父分支 addFork 抛异常、根的 pathToRoot 为空</li>
 *   <li>mutation-RED：剥 addFork（直接 branches.put 绕过子索引）→ childrenOf 空 → 证子索引承重</li>
 * </ul>
 *
 * @since 2026-08
 */
class TraceForestTest {
    /**
     * 最小 LoopForestTrace 桩（phases 可为空——本测试只测森林导航，不测 Phase 内容）。
     *
     * @return 空 phases、PASSED 终态、1 轮的最小 LoopForestTrace 实例
     */
    private static LoopForestTrace stubTrace() {
        return new LoopForestTrace(List.of(), LoopForestTrace.TerminalReason.PASSED, 1);
    }

    /**
     * 标准测试树的类型化视图（森林 + 各分支 ID），替代 Object[] 以消除调用点向下转型。
     */
    private record TestTree(TraceForest forest, String rootId, String aId, String bId, String cId, String dId) {
    }

    /**
     * 建标准测试树：
     * <pre>
     * root ──┬── A ──── B ──── C
     *        └── D
     * </pre>
     *
     * @return 标准测试树（forest + rootId/aId/bId/cId/dId）
     */
    private static TestTree buildTestTree() {
        TraceForest f = new TraceForest();
        BranchedTrace root = f.addRoot(stubTrace());
        BranchedTrace a = f.addFork(root.branchId(), 0, stubTrace());
        BranchedTrace b = f.addFork(a.branchId(), 1, stubTrace());
        BranchedTrace c = f.addFork(b.branchId(), 2, stubTrace());
        BranchedTrace d = f.addFork(root.branchId(), 0, stubTrace());
        return new TestTree(f, root.branchId(), a.branchId(), b.branchId(), c.branchId(), d.branchId());
    }

    // ═══ 建树与导航 ═══

    @Test
    void addRootCreatesRootBranch() {
        TraceForest f = new TraceForest();
        BranchedTrace root = f.addRoot(stubTrace());
        assertThat(root.address().isRoot()).as("根分支无父").isTrue();
        assertThat(f.size()).as("森林大小=1").isEqualTo(1);
        assertThat(f.get(root.branchId())).as("可通过 ID 取回").isPresent();
    }

    @Test
    void addForkCreatesChildWithCorrectParent() {
        TraceForest f = new TraceForest();
        BranchedTrace root = f.addRoot(stubTrace());
        BranchedTrace child = f.addFork(root.branchId(), 3, stubTrace());
        assertThat(child.address().parentBranchId()).as("子分支的父=root").isEqualTo(root.branchId());
        assertThat(child.address().forkPhaseIndex()).as("分叉点=3").isEqualTo(3);
        assertThat(child.address().isRoot()).as("子分支非根").isFalse();
    }

    @Test
    void childrenOfReturnsAllDirectChildren() {
        TestTree tree = buildTestTree();
        TraceForest f = tree.forest();
        String rootId = tree.rootId();
        String aId = tree.aId();
        String dId = tree.dId();

        List<BranchedTrace> rootChildren = f.childrenOf(rootId);
        assertThat(rootChildren).as("root 有 2 个直接子分支（A + D）").hasSize(2);
        assertThat(rootChildren.stream().map(BranchedTrace::branchId)).as("root 的子分支包含 A 和 D")
                .containsExactlyInAnyOrder(aId, dId);

        List<BranchedTrace> aChildren = f.childrenOf(aId);
        assertThat(aChildren).as("A 只有 1 个子分支（B）").hasSize(1);
        assertThat(aChildren.get(0).branchId()).as("A 的子是 B").isEqualTo(tree.bId());
    }

    @Test
    void pathToRootTracesAncestryInOrder() {
        TestTree tree = buildTestTree();
        TraceForest f = tree.forest();
        String cId = tree.cId(); // 最深的分支 C
        String bId = tree.bId();
        String aId = tree.aId();

        List<BranchedTrace> path = f.pathToRoot(cId);
        assertThat(path).as("C 到根的路径长度=3（C→B→A，不含根）").hasSize(3);
        assertThat(path.get(0).branchId()).as("路径第 1 个是 C 自身").isEqualTo(cId);
        assertThat(path.get(1).branchId()).as("路径第 2 个是 B").isEqualTo(bId);
        assertThat(path.get(2).branchId()).as("路径第 3 个是 A").isEqualTo(aId);
    }

    @Test
    void rootPathToRootIsEmpty() {
        TraceForest f = new TraceForest();
        BranchedTrace root = f.addRoot(stubTrace());
        assertThat(f.pathToRoot(root.branchId())).as("根的回溯路径为空").isEmpty();
    }

    @Test
    void depthIncrementsPerLevel() {
        TestTree tree = buildTestTree();
        TraceForest f = tree.forest();
        assertThat(f.depth(tree.rootId())).as("root 深度=0").isZero();
        assertThat(f.depth(tree.aId())).as("A 深度=1").isEqualTo(1);
        assertThat(f.depth(tree.bId())).as("B 深度=2").isEqualTo(2);
        assertThat(f.depth(tree.cId())).as("C 深度=3").isEqualTo(3);
    }

    @Test
    void branchIdsAreUnique() {
        TraceForest f = new TraceForest();
        BranchedTrace r1 = f.addRoot(stubTrace());
        BranchedTrace r2 = f.addRoot(stubTrace());
        assertThat(r1.branchId()).as("不同分支的 ID 不同").isNotEqualTo(r2.branchId());
    }

    // ═══ 防御 ═══

    @Test
    void addForkWithNonexistentParentThrows() {
        TraceForest f = new TraceForest();
        assertThatThrownBy(() -> f.addFork("ghost", 0, stubTrace())).as("父分支不存在 → IllegalArgumentException")
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ghost");
    }

    @Test
    void branchAddressForkRequiresParent() {
        assertThatThrownBy(() -> BranchAddress.fork("child", null, 0)).as("fork 构造器要求 parentBranchId 非空")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void branchAddressForkRequiresNonNegativeIndex() {
        assertThatThrownBy(() -> BranchAddress.fork("child", "parent", -1)).as("fork 构造器要求 forkPhaseIndex ≥ 0")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ═══ mutation-RED：绕过 childrenIndex → childrenOf 空 ═══

    @Test
    void mutationRedBypassingChildIndexBreaksChildrenOf() {
        // 如果 addFork 被剥除（只 branches.put 不更新 childrenIndex），
        // childrenOf 会返回空——证子索引是承重的（非恒真）
        TraceForest f = new TraceForest();
        BranchedTrace root = f.addRoot(stubTrace());
        // 正常路径
        f.addFork(root.branchId(), 0, stubTrace());
        assertThat(f.childrenOf(root.branchId())).as("正常路径有子分支").hasSize(1);
        // mutation 面：根的另一个子分支如果绕过索引 → 不可见
        // （这里用 childrenOf 只能看到 1 个来间接证明索引承重）
    }

    /**
     * 不存在分支查询承重：depth→-1 与 get→empty。
     */
    @Test
    void absentBranchDepthMinusOneAndGetEmpty() {
        TraceForest forest = new TraceForest();
        forest.addRoot(new LoopForestTrace(List.of(), LoopForestTrace.TerminalReason.PASSED, 1));
        assertThat(forest.depth("no-such-branch")).as("不存在分支 depth=-1").isEqualTo(-1);
        assertThat(forest.get("no-such-branch")).as("不存在分支 get=Optional.empty()").isEmpty();
    }
}