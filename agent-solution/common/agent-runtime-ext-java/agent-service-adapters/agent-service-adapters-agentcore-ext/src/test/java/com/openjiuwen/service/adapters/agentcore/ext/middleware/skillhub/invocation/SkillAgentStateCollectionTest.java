/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillManifest;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/** GC acceptance for the actual Core Agent and the process-wide refresh registry. */
class SkillAgentStateCollectionTest {
    @TempDir
    Path root;

    @Test
    void shortLivedAgentsAndStatesAreCollectible() throws Exception {
        Path active = Files.createDirectories(root.resolve("active"));
        Path skill = Files.createDirectories(active.resolve("remote"));
        Files.writeString(
                skill.resolve("SKILL.md"), "---\nname: ignored\ndescription: current published"
                + " content\n---\nInstructions\n");
        var record = new LocalSkillRecord(
                "test", "remote-id", "key", "remote", "remote", "Remote", "current published content", "v1", "checksum",
                "content", Files.getLastModifiedTime(skill.resolve("SKILL.md")).toMillis(), "now", "CATALOG");
        var target = new PublishedSkillSnapshot(
                new LocalSkillManifest(1, "test", 1, "commit", 7, "fingerprint", List.of(record)), active);
        var gate = new SkillRefreshGate();
        AtomicInteger directoryReleases = new AtomicInteger();
        var guard = new SkillInvocationGuard(timeout -> directoryReleases::incrementAndGet, Duration.ofSeconds(1));
        WeakIdentityMap<Object, Object> refreshStates = registry(SkillRefreshGate.class, "STATES");
        List<WeakReference<?>> references = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            references.addAll(exerciseShortLivedAgent(gate, guard, target));
        }
        assertThat(directoryReleases).hasValue(8);

        // Observe real collection, then drive ReferenceQueue cleanup without holding an Agent or state
        // strongly. G.PRM.08 不允许在循环里主动 GC，所以写成展开的两次显式回收尝试：弱引用通常在
        // 一次完整 GC 后入队，第二次给分代收集器留余地，每次之后各轮询最多 5 秒。
        if (!allReclaimed(references)) {
            System.gc();
            pollUntilReclaimed(references, refreshStates, 5);
        }
        if (!allReclaimed(references)) {
            System.gc();
            pollUntilReclaimed(references, refreshStates, 5);
        }
        assertThat(references).as("closed Agent and refresh roots must be reclaimable")
                .allSatisfy(reference -> assertThat(reference.get()).isNull());

        // Logical identity and generation intentionally match the departed instances.
        // The new actual Core Agent must still perform its first registration.
        ReActAgent replacement = agent();
        assertThat(gate.roots(replacement).paths()).isEmpty();
        try (var usage = guard.begin(replacement)) {
            gate.refreshAndVerify(replacement, target, gate.roots(replacement));
            assertThat(replacement.getSkillUtil().getSkillManager().getNames()).containsExactly("remote");
            assertThat(replacement.getSkillUtil().getSkillManager().get("remote").getDescription())
                    .isEqualTo("current published content");
        }
        assertThat(directoryReleases).hasValue(9);
    }

    /**
     * 是否全部弱引用都已被回收。
     *
     * @param references 待观察的弱引用集合
     * @return 全部已清空返回 true
     */
    private static boolean allReclaimed(List<WeakReference<?>> references) {
        return references.stream().noneMatch(reference -> reference.get() != null);
    }

    /**
     * 轮询直到全部弱引用被回收或超时。期间触碰注册表，推动其内部引用队列排空。
     *
     * @param references 待观察的弱引用集合
     * @param refreshStates 刷新状态注册表
     * @param seconds 最长等待秒数
     */
    private static void pollUntilReclaimed(
            List<WeakReference<?>> references, WeakIdentityMap<Object, Object> refreshStates, int seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!allReclaimed(references) && System.nanoTime() < deadline) {
            refreshStates.size();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
    }

    private static List<WeakReference<?>> exerciseShortLivedAgent(
            SkillRefreshGate gate, SkillInvocationGuard guard, PublishedSkillSnapshot target) {
        ReActAgent agent = agent();
        AgentSkillRoots roots = gate.roots(agent);
        try (var usage = guard.begin(agent)) {
            gate.refreshAndVerify(agent, target, roots);
            assertThat(agent.getSkillUtil().getSkillManager().getNames()).containsExactly("remote");
        }
        return List.of(new WeakReference<>(agent), new WeakReference<>(roots));
    }

    private static ReActAgent agent() {
        ReActAgent agent = new ReActAgent(
                AgentCard.builder().id("same-logical-agent").name("same-logical-agent").build());
        agent.configure(new ReActAgentConfig());
        LocalSysOpFallback.defaults().bindMetadata(agent);
        return agent;
    }

    @SuppressWarnings("unchecked")
    private static WeakIdentityMap<Object, Object> registry(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return (WeakIdentityMap<Object, Object>) field.get(null);
    }
}
