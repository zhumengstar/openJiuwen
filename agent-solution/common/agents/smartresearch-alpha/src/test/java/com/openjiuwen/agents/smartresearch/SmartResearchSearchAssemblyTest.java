/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

/**
 * 搜索工具装配承重：无 Zhipu key 时，挂上去的 {@code web_search} 必须是
 * <b>本模块自持的限流版</b>（{@code ...smartresearch.tools.WikipediaSearchTool}），
 * 而不是 react-rails 发布 jar 里那个<b>没有限流治本</b>的同名工具。
 *
 * <p><b>为什么这条不能靠 {@code SmartResearchRailsTest} 的
 * {@code researcherAndWriterHaveSearchButVerifierDoesNot} 顶</b>：那条断言压在
 * 工具<b>名</b>（{@code web_search}）上，而两版工具名逐字相同——替换生效与否
 * 它全盲。这里压在<b>实现类</b>上。
 *
 * <p>双向：注入侧（key 为 null ⇒ 必须是本模块类）+ 对照侧（key 非 null ⇒
 * 必须仍是上游 Zhipu 工具）。少了对照侧，「无条件覆盖」也会绿。
 *
 * @since 2026-09-23
 */
// 装配改动**进程级** ResourceMgr 工具表，与 SmartResearchRailsTest 同款保险。
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchSearchAssemblyTest {
    private static SmartResearch sr(final String searchKey) {
        return SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey(searchKey).model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
    }

    private static Object registeredSearchTool() {
        return com.openjiuwen.core.runner.Runner.resourceMgr().getTool(SmartResearchBridge.SEARCH_TOOL_ID);
    }

    /**
     * 注入侧：无 Zhipu key ⇒ 限流版落到全局工具表。
     */
    @Test
    void withoutZhipuKeyResearcherGetsModuleRateLimitedSearchTool() {
        sr(null).buildRoleAgent(SmartResearch.Role.RESEARCHER, null);
        assertThat(registeredSearchTool())
                .as("无 key 时须换成本模块限流版（上游回落版无 RequestGate/退避/计数器）")
                .isInstanceOf(com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.class);
    }

    /**
     * 注入侧：writer 与 researcher 同款（采集面相同）。
     */
    @Test
    void withoutZhipuKeyWriterGetsModuleRateLimitedSearchTool() {
        sr(null).buildRoleAgent(SmartResearch.Role.WRITER, null);
        assertThat(registeredSearchTool())
                .isInstanceOf(com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.class);
    }

    /**
     * 对照侧：有 Zhipu key ⇒ 仍走上游内建搜索，替换不是无条件的。
     */
    @Test
    void withZhipuKeyBuiltinSearchToolIsKept() {
        sr("dummy").buildRoleAgent(SmartResearch.Role.RESEARCHER, null);
        assertThat(registeredSearchTool())
                .as("有 key 时不得被本模块工具顶掉")
                .isNotInstanceOf(com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.class);
        assertThat(registeredSearchTool().getClass().getName())
                .isEqualTo("com.openjiuwen.agents.reactrails.loopforest.search.ZhipuWebSearchTool");
    }

    /**
     * verifier 侧：无 key 也不得挂上采集工具（核查对象是笔记）。
     */
    @Test
    void verifierGetsNoSearchToolEvenWithoutKey() {
        sr(null).buildRoleAgent(SmartResearch.Role.VERIFIER, null);
        assertThat(registeredSearchTool())
                .as("verifier 不带采集")
                .isNull();
    }

    /**
     * fork 幽灵死工具接线锁（round-P69d 主张 1）：suite 缺省 forkEnabled=true 且
     * executor 未配置——桩返回 {@code status:"completed"} 的<b>假成功</b>文本，等于
     * 给每个角色挂一个必然骗模型的死工具。装配显式 {@code forkEnabled(false)} 后，
     * fork_subtask 必须从模型可见面（AbilityManager）与派发面（ResourceMgr）双双缺席。
     *
     * <p>mutation：去掉 {@code .forkEnabled(false)} → 两断言红（缺省 true 装回死工具）。
     */
    @Test
    void forkSubtaskIsNotOnAnyRoleFace() {
        for (SmartResearch.Role role : SmartResearch.Role.values()) {
            var agent = sr(null).buildRoleAgent(role, null);
            assertThat(agent.getAbilityManager().get(SmartResearchBridge.FORK_TOOL_ID))
                    .as("%s 模型可见面不得挂 fork_subtask 死工具（假成功桩）", role)
                    .isEmpty();
            assertThat(com.openjiuwen.core.runner.Runner.resourceMgr()
                    .getTool(SmartResearchBridge.FORK_TOOL_ID))
                    .as("%s 派发面不得注册 fork_subtask", role)
                    .isNull();
        }
    }

    /**
     * 实例 teardown 锁（round-P69d 主张 2）：装配后调用包私有 {@code teardown()}——
     * suite 侧经 Installation 句柄卸载、Bridge 侧 clearGlobalTools 兜底——进程级
     * ResourceMgr 六 id 必须全空。清场从此是本实例收尾，不再依赖「下一实例装配
     * 时顺带清」的跨实例副作用。
     *
     * <p>mutation：teardown 去掉 clearGlobalTools 调用 → 六 id 残留红（本用例唯一
     * 判别面）。诚实边界：installations.uninstall() 的独立清理面（per-agent
     * rail 注销与 AbilityManager 卡）在本断言面内被 clearGlobalTools 支配——
     * 去掉 uninstall 循环本用例照绿；fresh-agent-per-phase 装配下该面无离线
     * 观测缝，不做假声称。
     */
    @Test
    void teardownClearsProcessGlobalToolTable() {
        SmartResearch research = sr(null);
        research.buildRoleAgent(SmartResearch.Role.RESEARCHER, null);
        research.buildRoleAgent(SmartResearch.Role.WRITER, null);
        assertThat(registeredSearchTool())
                .as("前置：装配后全局表确有工具（非 vacuous）")
                .isNotNull();
        research.teardown();
        for (String id : SmartResearchBridge.ALL_TOOL_IDS) {
            assertThat(com.openjiuwen.core.runner.Runner.resourceMgr().getTool(id))
                    .as("teardown 后 %s 必须从进程级表移除", id)
                    .isNull();
        }
    }

    /**
     * 全局 ResourceMgr 清场——与 SmartResearchRailsTest 同款，防序依赖。
     */
    @AfterEach
    void clearGlobalToolTable() {
        for (String id : SmartResearchBridge.ALL_TOOL_IDS) {
            com.openjiuwen.core.runner.Runner.resourceMgr().removeTool(id,
                    null, com.openjiuwen.core.runner.base.TagMatchStrategy.ANY,
                    true);
        }
    }
}