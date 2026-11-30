/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillManifest;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PreparedSkillPlan;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

/**
 * Registry refresh must match the published snapshot exactly, including business-root conflicts,
 * mixed-case markdown names and the failures Core would otherwise swallow.
 *
 * @since 2026-10-23
 */
class SkillRefreshGateTest {
    @TempDir
    Path temp;

    @Test
    void realCoreAddsUpdatesDeletesAndPreservesIndependentRoot() throws Exception {
        var agent = agent();
        var gate = new SkillRefreshGate();
        Path active = Files.createDirectories(temp.resolve("active"));
        Path business = write(temp.resolve("business/own"), "business");
        agent.getSkillUtil().getSkillManager().register(business);
        Path managed = write(active.resolve("remote"), "first");
        gate.refreshAndVerify(agent, snapshot(active, 1, managed, "first"), gate.roots(agent));
        assertThat(agent.getSkillUtil().getSkillManager().getNames()).containsExactlyInAnyOrder("remote", "own");
        long old = Files.getLastModifiedTime(managed.resolve("SKILL.md")).toMillis();
        write(managed, "changed");
        Files.setLastModifiedTime(managed.resolve("SKILL.md"), FileTime.fromMillis(old + 2000));
        gate.refreshAndVerify(agent, snapshot(active, 2, managed, "changed"), gate.roots(agent));
        assertThat(agent.getSkillUtil().getSkillManager().get("remote").getDescription()).isEqualTo("changed");
        Files.delete(managed.resolve("SKILL.md"));
        Files.delete(managed);
        gate.refreshAndVerify(agent, snapshot(active, 3, null, ""), gate.roots(agent));
        assertThat(agent.getSkillUtil().getSkillManager().getNames()).containsExactly("own");
    }

    @Test
    void conflictingBusinessNameFailsBeforeRegistryRefresh() throws Exception {
        var agent = agent();
        var gate = new SkillRefreshGate();
        Path business = write(temp.resolve("business/remote"), "business");
        agent.getSkillUtil().getSkillManager().register(business);
        Path active = Files.createDirectories(temp.resolve("active"));
        Path managed = write(active.resolve("remote"), "hub");
        assertThatThrownBy(() -> gate.refreshAndVerify(agent, snapshot(active, 1, managed, "hub"), gate.roots(agent)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("conflict");
        assertThat(agent.getSkillUtil().getSkillManager().get("remote").getDirectory()).isEqualTo(business);
    }

    @Test
    void publicationRejectsCaseInsensitiveNameInBusinessRoot() throws Exception {
        var agent = agent();
        var gate = new SkillRefreshGate();
        Path active = Files.createDirectories(temp.resolve("active"));
        Path managed = write(temp.resolve("staged/remote"), "hub");
        Path businessRoot = Files.createDirectories(temp.resolve("business"));
        write(businessRoot.resolve("REMOTE"), "business");
        gate.roots(agent).register(businessRoot, "business");
        var candidate = snapshot(active, 1, managed, "hub").manifest();
        var plan = new PreparedSkillPlan(0, candidate, Map.of("id", managed));

        assertThatThrownBy(() -> gate.validatePublication(plan, active)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conflicts");
        try (var published = Files.list(active)) {
            assertThat(published).isEmpty();
        }
        Files.delete(businessRoot.resolve("REMOTE/SKILL.md"));
        Files.delete(businessRoot.resolve("REMOTE"));
        gate.validatePublication(plan, active);
    }

    @Test
    void publicationMatchesCoreForMixedCaseMarkdownAndUnderscoreGroups() throws Exception {
        var agent = agent();
        var gate = new SkillRefreshGate();
        Path active = Files.createDirectories(temp.resolve("active"));
        Path managed = write(temp.resolve("staged/remote"), "hub");
        Path businessRoot = Files.createDirectories(temp.resolve("business"));
        Path business = write(businessRoot.resolve("_group/remote"), "business");
        Files.move(business.resolve("SKILL.md"), business.resolve("sKiLl.Md"));
        gate.roots(agent).register(businessRoot, "business");
        var plan = new PreparedSkillPlan(0, snapshot(active, 1, managed, "hub").manifest(), Map.of("id", managed));

        assertThatThrownBy(() -> gate.validatePublication(plan, active)).hasMessageContaining("conflicts");
        assertThatThrownBy(() -> gate.refreshAndVerify(agent, snapshot(active, 1, managed, "hub"), gate.roots(agent)))
                .hasMessageContaining("conflicts");
        assertThat(agent.getSkillUtil().getSkillManager().getNames()).isEmpty();
    }

    @Test
    void publicationStopsAtSkillAndSkipsOnlyCoreExcludedGroups() throws Exception {
        var agent = agent();
        var gate = new SkillRefreshGate();
        Path active = Files.createDirectories(temp.resolve("active"));
        Path managed = write(temp.resolve("staged/remote"), "hub");
        Path businessRoot = Files.createDirectories(temp.resolve("business"));
        write(businessRoot.resolve("assets/remote"), "ignored by core");
        write(businessRoot.resolve(".hidden/remote"), "ignored by core");
        write(businessRoot.resolve("outer"), "outer skill");
        write(businessRoot.resolve("outer/remote"), "nested resources are not a separate skill");
        gate.roots(agent).register(businessRoot, "business");
        gate.validatePublication(
                new PreparedSkillPlan(0, snapshot(active, 1, managed, "hub").manifest(), Map.of("id", managed)),
                active);
    }

    private ReActAgent agent() {
        var agent = new ReActAgent(AgentCard.builder().id("test").name("test").build());
        agent.configure(new ReActAgentConfig());
        LocalSysOpFallback.defaults().bindMetadata(agent);
        return agent;
    }

    private Path write(Path directory, String description) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(
                directory.resolve("SKILL.md"), "---\nname: ignored\ndescription:" + " " + description
                + "\n---\nInstructions\n");
        return directory;
    }

    private PublishedSkillSnapshot snapshot(
            Path active, long generation, Path directory, String description) throws Exception {
        List<LocalSkillRecord> records = directory == null ? List.of()
                : List.of(
                new LocalSkillRecord(
                "openjiuwen", "id", "key", "remote", "remote", "Remote", description, "1", "checksum", "content",
                Files.getLastModifiedTime(directory.resolve("SKILL.md")).toMillis(), "now", "hub"));
        return new PublishedSkillSnapshot(
                new LocalSkillManifest(1, "openjiuwen", generation, "commit", generation, "fingerprint", records),
                active);
    }
}
