/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.message_handler.command_parser;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link SlashCommandParser} 的斜杠命令解析逻辑。
 *
 * <p>对齐 Python {@code message_handler/command_parser/slash_command.py} 的行为预期。
 *
 * @since 0.2.0
 */
class SlashCommandParserTest {

    // ── parseChannelControlText ────────────────────────

    @Test
    void parse_null_returnsNone() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText(null);
        assertEquals(ParsedControlAction.NONE, result.getAction());
    }

    @Test
    void parse_empty_returnsNone() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("");
        assertEquals(ParsedControlAction.NONE, result.getAction());
    }

    @Test
    void parse_multiline_returnsNone() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/new_session\n/mode agent");
        assertEquals(ParsedControlAction.NONE, result.getAction());
    }

    @Test
    void parse_unknownCommand_returnsNone() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("hello world");
        assertEquals(ParsedControlAction.NONE, result.getAction());
    }

    // /new_session

    @Test
    void parse_newSessionExact_returnsNewSessionOk() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/new_session");
        assertEquals(ParsedControlAction.NEW_SESSION_OK, result.getAction());
    }

    @Test
    void parse_newSessionWithExtra_returnsNewSessionBad() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/new_session extra");
        assertEquals(ParsedControlAction.NEW_SESSION_BAD, result.getAction());
    }

    // /skills list

    @Test
    void parse_skillsListExact_returnsSkillsOk() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/skills list");
        assertEquals(ParsedControlAction.SKILLS_OK, result.getAction());
    }

    @Test
    void parse_skillsListCaseInsensitive_returnsSkillsOk() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/Skills List");
        assertEquals(ParsedControlAction.SKILLS_OK, result.getAction());
    }

    // /mode

    @Test
    void parse_modeAgent_returnsModeOkWithSub() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/mode agent");
        assertEquals(ParsedControlAction.MODE_OK, result.getAction());
        assertEquals("agent", result.getModeSubcommand());
    }

    @Test
    void parse_modeCodePlan_returnsModeOkWithSub() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/mode code.plan");
        assertEquals(ParsedControlAction.MODE_OK, result.getAction());
        assertEquals("code.plan", result.getModeSubcommand());
    }

    @Test
    void parse_modeInvalid_returnsModeBad() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/mode invalid");
        assertEquals(ParsedControlAction.MODE_BAD, result.getAction());
    }

    // /switch

    @Test
    void parse_switchPlan_returnsSwitchOkWithSub() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/switch plan");
        assertEquals(ParsedControlAction.SWITCH_OK, result.getAction());
        assertEquals("plan", result.getSwitchSubcommand());
    }

    @Test
    void parse_switchInvalid_returnsSwitchBad() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/switch invalid");
        assertEquals(ParsedControlAction.SWITCH_BAD, result.getAction());
    }

    // /branch

    @Test
    void parse_branchExact_returnsBranchOkWithEmptyName() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/branch");
        assertEquals(ParsedControlAction.BRANCH_OK, result.getAction());
        assertEquals("", result.getBranchName());
    }

    @Test
    void parse_branchWithName_returnsBranchOkWithName() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/branch feature-x");
        assertEquals(ParsedControlAction.BRANCH_OK, result.getAction());
        assertEquals("feature-x", result.getBranchName());
    }

    // /rewind

    @Test
    void parse_rewindExact_returnsRewindBad() {
        // Python 行为：单独 /rewind 返回 REWIND_BAD（缺轮次号）
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/rewind");
        assertEquals(ParsedControlAction.REWIND_BAD, result.getAction());
    }

    @Test
    void parse_rewindWithTurn_returnsRewindOkWithTurn() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/rewind 3");
        assertEquals(ParsedControlAction.REWIND_OK, result.getAction());
        assertEquals(3, result.getRewindTurn());
    }

    @Test
    void parse_rewindZero_returnsRewindBad() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/rewind 0");
        assertEquals(ParsedControlAction.REWIND_BAD, result.getAction());
    }

    @Test
    void parse_rewindNonNumeric_returnsRewindBad() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/rewind abc");
        assertEquals(ParsedControlAction.REWIND_BAD, result.getAction());
    }

    @Test
    void parse_rewindConfirmWithTurn_returnsRewindConfirm() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/rewind confirm 5");
        assertEquals(ParsedControlAction.REWIND_CONFIRM, result.getAction());
        // rewind confirm 走 rewindPendingTurn（"Original pending rewind turn (for confirm/cancel)"）
        assertEquals(5, result.getRewindPendingTurn());
    }

    @Test
    void parse_rewindCancel_returnsRewindCancel() {
        ParsedChannelControl result = SlashCommandParser.parseChannelControlText("/rewind cancel");
        assertEquals(ParsedControlAction.REWIND_CANCEL, result.getAction());
    }

    // ── isControlLikeForImBatching ─────────────────────

    @Test
    void isControlLike_null_returnsFalse() {
        assertFalse(SlashCommandParser.isControlLikeForImBatching(null));
    }

    @Test
    void isControlLike_empty_returnsFalse() {
        assertFalse(SlashCommandParser.isControlLikeForImBatching(""));
    }

    @Test
    void isControlLike_multiline_returnsFalse() {
        assertFalse(SlashCommandParser.isControlLikeForImBatching("/mode agent\n/mode code"));
    }

    @Test
    void isControlLike_newSession_returnsTrue() {
        assertTrue(SlashCommandParser.isControlLikeForImBatching("/new_session"));
    }

    @Test
    void isControlLike_modeAgent_returnsTrue() {
        assertTrue(SlashCommandParser.isControlLikeForImBatching("/mode agent"));
    }

    @Test
    void isControlLike_switchPlan_returnsTrue() {
        assertTrue(SlashCommandParser.isControlLikeForImBatching("/switch plan"));
    }

    @Test
    void isControlLike_branch_returnsTrue() {
        assertTrue(SlashCommandParser.isControlLikeForImBatching("/branch feature"));
    }

    @Test
    void isControlLike_rewind_returnsTrue() {
        assertTrue(SlashCommandParser.isControlLikeForImBatching("/rewind 3"));
    }

    @Test
    void isControlLike_skillsList_returnsTrue() {
        assertTrue(SlashCommandParser.isControlLikeForImBatching("/skills list"));
    }

    @Test
    void isControlLike_normalText_returnsFalse() {
        assertFalse(SlashCommandParser.isControlLikeForImBatching("帮我写个函数"));
    }

    // ── formatSkillsListForNotice ───────────────────────

    @Test
    void formatSkills_nullPayload_returnsEmptyNotice() {
        assertEquals("暂无技能数据。", SlashCommandParser.formatSkillsListForNotice(null, 50));
    }

    @Test
    void formatSkills_errorPayload_returnsFailedNotice() {
        Map<String, Object> payload = Map.of("error", "timeout");
        assertEquals("获取技能列表失败: timeout", SlashCommandParser.formatSkillsListForNotice(payload, 50));
    }

    @Test
    void formatSkills_emptySkills_returnsNoSkillsNotice() {
        Map<String, Object> payload = Map.of("skills", List.of());
        assertEquals("当前无可用技能。", SlashCommandParser.formatSkillsListForNotice(payload, 50));
    }

    @Test
    void formatSkills_missingSkillsKey_returnsNoSkillsNotice() {
        Map<String, Object> payload = Map.of("other", "value");
        assertEquals("当前无可用技能。", SlashCommandParser.formatSkillsListForNotice(payload, 50));
    }

    @Test
    void formatSkills_normalPayload_returnsFormattedNotice() {
        Map<String, Object> skill1 = Map.of("name", "搜索", "desc", "网络搜索", "src", "builtin");
        Map<String, Object> skill2 = Map.of("name", "计算器", "desc", "数学计算");
        Map<String, Object> payload = Map.of("skills", List.of(skill1, skill2));

        String result = SlashCommandParser.formatSkillsListForNotice(payload, 50);
        assertTrue(result.contains("- 搜索: 网络搜索 [builtin]"));
        assertTrue(result.contains("- 计算器: 数学计算"));
    }

    @Test
    void formatSkills_truncatesAtMaxItems() {
        Map<String, Object> skill1 = Map.of("name", "技能A", "desc", "描述A");
        Map<String, Object> skill2 = Map.of("name", "技能B", "desc", "描述B");
        Map<String, Object> skill3 = Map.of("name", "技能C", "desc", "描述C");
        Map<String, Object> payload = Map.of("skills", List.of(skill1, skill2, skill3));

        String result = SlashCommandParser.formatSkillsListForNotice(payload, 2);
        assertTrue(result.contains("技能A"));
        assertTrue(result.contains("技能B"));
        assertTrue(result.contains("共 3 个技能"));
    }

    @Test
    void formatSkills_longDescriptionTruncated() {
        String longDesc = "a".repeat(250);
        Map<String, Object> skill = Map.of("name", "测试", "desc", longDesc);
        Map<String, Object> payload = Map.of("skills", List.of(skill));

        String result = SlashCommandParser.formatSkillsListForNotice(payload, 50);
        assertTrue(result.contains("…"));
        // 截断后应该是 200 字符 + …
        assertTrue(result.length() < longDesc.length() + 50);
    }
}
