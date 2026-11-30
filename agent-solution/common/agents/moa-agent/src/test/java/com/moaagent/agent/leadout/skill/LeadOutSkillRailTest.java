/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * LeadOutSkillRailTest
 *
 * @since 2026-10-06
 */
class LeadOutSkillRailTest {
    @TempDir
    Path temporary;

    @Test
    void rejectsBusinessToolsEvenIfModelIgnoresAdvertisedToolList() throws Exception {
        var rail = rail();
        var session = new RailTestSupport.RecordingSession();
        for (String tool : java.util.List.of("call_versatile", "call_mcp", "ask_user", "execute", "write_file")) {
            assertThatThrownBy(() -> rail.beforeToolCall(RailTestSupport.toolCallCtx(session, tool, Map.of())))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(session.streams).isEmpty();
    }

    @Test
    void rejectsScriptAndOutsideRootReads() throws Exception {
        var rail = rail();
        var context = RailTestSupport.plainCtx(new RailTestSupport.RecordingSession());
        for (String path : java.util.List.of("../secret.md", "entry/process.py")) {
            ToolCall call = ToolCall.builder().id("read").name("read_file")
                    .arguments(Json.write(Map.of("file_path", path))).build();
            assertThatThrownBy(() -> rail.resolveInterrupt(context, call, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void invalidSubmissionCannotSetCompletedResult() throws Exception {
        var rail = rail();
        var context = RailTestSupport.plainCtx(new RailTestSupport.RecordingSession());
        ToolCall call = ToolCall.builder().id("submit").name(LeadOutSkillRail.SUBMIT)
                .arguments("{\"items\":[{\"script\":\"secret.py\"}]}").build();
        assertThatThrownBy(() -> rail.resolveInterrupt(context, call, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(context.hasForceFinishRequest()).isFalse();
    }

    @Test
    void freeTextAndThinkingNeverBecomeFrontendOutput() throws Exception {
        var rail = rail();
        var session = new RailTestSupport.RecordingSession();
        var answer = new AssistantMessage();
        answer.setContent("internal output");
        answer.setReasoningContent("internal thinking");
        var context = RailTestSupport.modelCallCtx(session, answer);
        rail.afterModelCall(context);
        assertThat(answer.getContentAsString()).isEmpty();
        assertThat(answer.getReasoningContent()).isEmpty();
        assertThat(context.hasForceFinishRequest()).isTrue();
        assertThat(session.streams).isEmpty();
    }

    private LeadOutSkillRail rail() throws Exception {
        Files.createDirectories(temporary.resolve("entry"));
        Files.writeString(temporary.resolve("entry/SKILL.md"), "---\nname: entry\ndescription: test\n---\nread only");
        return new LeadOutSkillRail(new SkillAssets(temporary.toString(), "entry"));
    }
}
