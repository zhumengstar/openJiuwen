/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Compatibility tests for {@link RecapPrompts}, mirroring Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/recap_prompts.py}.
 */
class RecapPromptsTest {

    @Test
    void recentMessageWindowConstantMatchesPython() {
        assertThat(RecapPrompts.RECENT_MESSAGE_WINDOW).isEqualTo(30);
    }

    @Nested
    @DisplayName("buildRecapPrompt")
    class BuildRecap {

        @Test
        void englishOmitsMemoryAndModeWhenBothNull() {
            String prompt = RecapPrompts.buildRecapPrompt(null, "en", null);
            assertThat(prompt).contains("The user is requesting a quick recap");
            assertThat(prompt).contains("1-3 short sentences");
            assertThat(prompt).doesNotContain("Session memory");
            assertThat(prompt).doesNotContain("Authoritative runtime state");
        }

        @Test
        void englishIncludesMemoryBlockWhenProvided() {
            String prompt = RecapPrompts.buildRecapPrompt("remembered: yes", "en", null);
            assertThat(prompt).contains("Session memory (broader context):\nremembered: yes\n\n");
        }

        @Test
        void englishIncludesAuthoritativeModeWhenProvided() {
            String prompt = RecapPrompts.buildRecapPrompt(null, "en", "code");
            assertThat(prompt).contains("Authoritative runtime state:");
            assertThat(prompt).contains("- Current mode: code");
        }

        @Test
        void englishHandlesUnknownLanguageAsEnglish() {
            String prompt = RecapPrompts.buildRecapPrompt(null, "ja", null);
            assertThat(prompt).contains("The user is requesting a quick recap");
        }

        @Test
        void chineseOutputForZhLanguage() {
            String prompt = RecapPrompts.buildRecapPrompt(null, "zh", "agent");
            assertThat(prompt).contains("用户正在请求当前会话的快速回顾");
            assertThat(prompt).contains("1-3个短句");
            assertThat(prompt).contains("Authoritative runtime state:");
        }

        @Test
        void modeBlockComesAfterMemoryBlock() {
            String prompt = RecapPrompts.buildRecapPrompt("mem", "en", "code");
            int memIdx = prompt.indexOf("Session memory");
            int modeIdx = prompt.indexOf("Authoritative runtime state");
            assertThat(memIdx).isNotNegative();
            assertThat(modeIdx).isNotNegative();
            assertThat(modeIdx).isGreaterThan(memIdx);
        }
    }

    @Nested
    @DisplayName("buildBtwPrompt")
    class BuildBtw {

        @Test
        void englishIncludesSystemReminder() {
            String prompt = RecapPrompts.buildBtwPrompt("what is X?", "en");
            assertThat(prompt).contains("<system-reminder>");
            assertThat(prompt).contains("side question from the user");
            assertThat(prompt).contains("NO tools available");
            assertThat(prompt).contains("\nQuestion: what is X?\n");
        }

        @Test
        void chineseOutputForZhLanguage() {
            String prompt = RecapPrompts.buildBtwPrompt("X 是什么?", "zh");
            assertThat(prompt).contains("请用中文回答这个侧问题");
            assertThat(prompt).contains("问题：X 是什么?");
            assertThat(prompt).contains("<system-reminder>");
        }

        @Test
        void unknownLanguageFallsBackToEnglish() {
            String prompt = RecapPrompts.buildBtwPrompt("what?", "fr");
            assertThat(prompt).contains("Question: what?");
        }
    }
}
