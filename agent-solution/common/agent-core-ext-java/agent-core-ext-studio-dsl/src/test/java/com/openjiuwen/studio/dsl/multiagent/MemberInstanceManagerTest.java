/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.core.Member;
import com.openjiuwen.studio.dsl.multiagent.instance.MemberInstanceManager;
import com.openjiuwen.studio.dsl.multiagent.support.ScriptedAgent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * L2 §7.4 {@code MemberInstanceManagerTest} — lazy loading, active-instance caching and the
 * {@code ir_path} cache gated by {@code AGENT_CACHE_ENABLE} + published config.
 *
 * @since 0.1.1
 */
class MemberInstanceManagerTest {
    private static final String CACHE_PROPERTY = "AGENT_CACHE_ENABLE";

    @AfterEach
    void clearCacheFlag() {
        System.clearProperty(CACHE_PROPERTY);
    }

    @Test
    void lazyLoadCreatesOnceAndCachesActiveInstance() {
        MemberInstanceManager manager = new MemberInstanceManager();
        ScriptedAgent agent = new ScriptedAgent();
        manager.registerMemberType("m", AgentConfig.builder().id("m").factory(cfg -> agent).build());

        Member first = manager.getMemberInstance("m").orElseThrow();
        Member second = manager.getMemberInstance("m").orElseThrow();
        assertThat(first).isNotNull();
        assertThat(second).isSameAs(first);
        assertThat(manager.getActiveMembers()).containsKey("m");
    }

    @Test
    void unregisteredMemberYieldsNull() {
        MemberInstanceManager manager = new MemberInstanceManager();
        assertThat(manager.getMemberInstance("ghost")).isEmpty();
    }

    @Test
    void missingFactoryFailsWithDistinguishableError() {
        MemberInstanceManager manager = new MemberInstanceManager();
        manager.registerMemberType("m", AgentConfig.builder().id("m").build());

        assertThatThrownBy(() -> manager.getMemberInstance("m"))
                .isInstanceOf(BaseError.class)
                .hasMessageContaining("Undefined config or member class");
    }

    @Test
    void factoryFailureIsWrappedWithMemberId() {
        MemberInstanceManager manager = new MemberInstanceManager();
        manager.registerMemberType("m", AgentConfig.builder().id("m")
                .factory(cfg -> {
                    throw new IllegalStateException("boom");
                }).build());

        assertThatThrownBy(() -> manager.getMemberInstance("m"))
                .isInstanceOf(BaseError.class)
                .hasMessageContaining("Failed to load member m")
                .hasMessageContaining("boom");
    }

    @Test
    void irPathCacheRequiresFlagAndPublishedConfig() {
        MemberInstanceManager manager = new MemberInstanceManager();
        ScriptedAgent agent = new ScriptedAgent();
        java.util.concurrent.atomic.AtomicInteger m3Constructed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger m2Constructed = new java.util.concurrent.atomic.AtomicInteger();
        manager.registerMemberType("m1", AgentConfig.builder().id("m1").irPath("ir://a").published(true)
                .factory(cfg -> agent).build());
        manager.registerMemberType("m3", AgentConfig.builder().id("m3").irPath("ir://a").published(true)
                .factory(cfg -> {
                    m3Constructed.incrementAndGet();
                    return new ScriptedAgent();
                }).build());
        // Same ir_path, not published → no cache hit even with the flag on.
        manager.registerMemberType("m2", AgentConfig.builder().id("m2").irPath("ir://a").published(false)
                .factory(cfg -> {
                    m2Constructed.incrementAndGet();
                    return new ScriptedAgent();
                }).build());
        System.setProperty(CACHE_PROPERTY, "true");

        manager.getMemberInstance("m1");
        // m3 hits the ir_path cache populated by m1 → its factory is never invoked
        manager.getMemberInstance("m3");
        assertThat(m3Constructed.get()).isEqualTo(0);
        assertThat(manager.cachedIrPaths()).containsExactly("ir://a");

        // not published → factory invoked despite the flag
        manager.getMemberInstance("m2");
        assertThat(m2Constructed.get()).isEqualTo(1);
        // active-instance cache still applies to the unpublished member
        manager.getMemberInstance("m2");
        assertThat(m2Constructed.get()).isEqualTo(1);
    }

    @Test
    void irPathCacheHitWhenFlagOnAndPublished() {
        MemberInstanceManager manager = new MemberInstanceManager();
        ScriptedAgent agent = new ScriptedAgent();
        manager.registerMemberType("m1", AgentConfig.builder().id("m1").irPath("ir://a").published(true)
                .factory(cfg -> agent).build());
        manager.registerMemberType("m2", AgentConfig.builder().id("m2").irPath("ir://a").published(true)
                .factory(cfg -> new ScriptedAgent()).build());
        System.setProperty(CACHE_PROPERTY, "true");

        Member first = manager.getMemberInstance("m1").orElseThrow();
        Member second = manager.getMemberInstance("m2").orElseThrow();
        // m2 hits the ir_path cache populated by m1 → same underlying agent.
        assertThat(second.getState()).isEqualTo(first.getState());
        assertThat(manager.cachedIrPaths()).containsExactly("ir://a");
    }

    @Test
    void listMembersListsActiveInstancesWithMemberType() {
        MemberInstanceManager manager = new MemberInstanceManager();
        manager.registerMemberType("m", AgentConfig.builder().id("m")
                .factory(cfg -> new ScriptedAgent()).build());
        // 仅注册不算活跃：list 为空、remove 返回 false（oracle remove_member 只认活跃实例）
        assertThat(manager.listMembers()).isEmpty();
        assertThat(manager.removeMember("m")).isFalse();
        // 懒加载后：list 以类型名描述活跃实例，remove 返回 true
        manager.getMemberInstance("m").orElseThrow();
        assertThat(manager.listMembers()).containsEntry("m", "Member");
        assertThat(manager.removeMember("m")).isTrue();
        assertThat(manager.listMembers()).doesNotContainKey("m");
        // 注册保留 → 仍可懒加载重建
        assertThat(manager.getMemberInstance("m")).isPresent();
    }

    @Test
    void removeMemberKeepsRegistrationForLazyReload() {
        MemberInstanceManager manager = new MemberInstanceManager();
        manager.registerMemberType("m", AgentConfig.builder().id("m")
                .factory(cfg -> new ScriptedAgent()).build());
        manager.getMemberInstance("m").orElseThrow(); // 实例化
        assertThat(manager.removeMember("m")).isTrue(); // 只删活跃实例，返回曾活跃
        assertThat(manager.removeMember("m")).isFalse(); // 注册项保留，再删返回 false
        assertThat(manager.getMemberInstance("m")).isPresent(); // 懒加载重建（oracle 语义）
    }

    @Test
    void listMembersListsActiveInstancesOnly() {
        MemberInstanceManager manager = new MemberInstanceManager();
        manager.registerMemberType("reg-only", AgentConfig.builder().id("reg-only")
                .factory(cfg -> new ScriptedAgent()).build());
        assertThat(manager.listMembers()).doesNotContainKey("reg-only");
        manager.getMemberInstance("reg-only");
        assertThat(manager.listMembers()).containsKey("reg-only");
    }

    @Test
    void memberStateDelegatesToUnderlyingAgent() {
        ScriptedAgent agent = new ScriptedAgent();
        Member member = new Member("m", agent);
        member.loadState("checkpoint-1");
        assertThat(member.getState()).contains("checkpoint-1");

        Member bare = new Member("bare", null);
        assertThat(bare.getState()).isEmpty();
        bare.loadState("x");
        assertThat(bare.getMemberId()).isEqualTo("bare");
    }

    @Test
    void pythonDefaultsCarriedInConfig() {
        AgentConfig config = AgentConfig.builder().id("m").build();
        assertThat(config.getExtraFields()).isEmpty();
        assertThat(config.isPublished()).isFalse();
        assertThat(List.of()).isEmpty();
    }
}
