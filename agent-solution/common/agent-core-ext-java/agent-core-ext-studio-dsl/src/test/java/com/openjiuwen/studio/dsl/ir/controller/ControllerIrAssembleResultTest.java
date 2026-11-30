/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * ControllerIrAssembleResult 测试（FEAT-031 §7）：成员工厂注入重建组配置（主 + 全部成员挂
 * factory）且不污染原结果；null 主 agent 组经私有构造器构造后也能容错。
 *
 * @since 0.1.2
 */
class ControllerIrAssembleResultTest {
    private static final class TestMember implements MemberAgent {
        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
            return Collections.emptyIterator();
        }

        @Override
        public Object getState() {
            return null;
        }

        @Override
        public void loadState(Object state) {
            // no-op
        }
    }

    @Test
    void withMemberFactoryRebuildsConfigsAndPreservesOriginal() {
        AgentConfig main = AgentConfig.builder().id("main").taskId("t").build();
        AgentConfig child = AgentConfig.builder().id("child").build();
        AgentGroupConfig group = AgentGroupConfig.builder()
                .groupId("g").groupName("G").description("d")
                .mainAgent(main).agents(List.of(main, child))
                .groupSettings(GroupSettings.defaults())
                .maxAgentCalls(7)
                .build();
        ControllerIrAssembleResult result =
                new ControllerIrAssembleResult(group, "main", 2, List.of("main"), path -> Map.of("k", "v"));
        Function<AgentConfig, MemberAgent> factory = cfg -> new TestMember();

        ControllerIrAssembleResult withFactory = result.withMemberFactory(factory);

        // 结果级注入：主 + 全部成员都挂 factory，其余字段保留
        assertThat(withFactory.rootAgentId()).isEqualTo("main");
        assertThat(withFactory.agentCount()).isEqualTo(2);
        assertThat(withFactory.referencePaths()).containsExactly("main");
        // childIrLoader 随重建结果保留（issue #440 E17：运行时图装配依赖它解析子流）
        assertThat(withFactory.childIrLoader()).isSameAs(result.childIrLoader());
        assertThat(withFactory.childIrLoader().apply("any")).containsEntry("k", "v");
        AgentGroupConfig rebuilt = withFactory.groupConfig();
        assertThat(rebuilt.getGroupId()).isEqualTo("g");
        assertThat(rebuilt.getMaxAgentCalls()).isEqualTo(7);
        assertThat(rebuilt.getMainAgent().getFactory()).isSameAs(factory);
        assertThat(rebuilt.getAgents()).extracting(AgentConfig::getFactory).containsOnly(factory);
        // 原装配结果不被污染（SDK 内部做 AgentConfig 复制）
        assertThat(result.groupConfig().getMainAgent().getFactory()).isNull();
        assertThat(group.getMainAgent().getFactory()).isNull();
    }

    @Test
    void withMemberFactoryToleratesNullMainAgent() throws ReflectiveOperationException {
        AgentGroupConfig group = nullMainAgentGroup();
        ControllerIrAssembleResult result = new ControllerIrAssembleResult(group, null, 0, List.of(), null);

        ControllerIrAssembleResult withFactory = result.withMemberFactory(cfg -> new TestMember());

        assertThat(withFactory.groupConfig().getMainAgent()).isNull();
        assertThat(withFactory.groupConfig().getMaxAgentCalls()).isEqualTo(3);
    }

    /**
     * 公开 builder 的 build() 强约束 mainAgent 非空，null-main 组只能经私有构造器构造。
     *
     * @return 主 agent 为 null 的组配置
     * @throws ReflectiveOperationException 私有构造器反射调用失败
     */
    private static AgentGroupConfig nullMainAgentGroup() throws ReflectiveOperationException {
        Constructor<AgentGroupConfig> ctor = AgentGroupConfig.class.getDeclaredConstructor(
                AgentGroupConfig.Builder.class);
        ctor.setAccessible(true);
        return ctor.newInstance(AgentGroupConfig.builder()
                .groupId("g").groupName("G").agents(List.of()).maxAgentCalls(3));
    }
}
