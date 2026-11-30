/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.routing;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link PendingInteraction} 的实例方法 {@code buildResumeContent}。
 *
 * <p>对齐 Python {@code interaction_context.py} 中 {@code build_resume_content} 的行为预期。
 *
 * @since 0.2.0
 */
class PendingInteractionTest {

    // ── buildResumeContent (dm mode) ───────────────────

    @Test
    void buildResumeContent_dmMode_includesOriginContentAndAnswer() {
        PendingInteraction pi = newPendingInteraction("dm");
        pi.setOriginContent("群聊原始消息");
        pi.setQuestion("你看到那个文件了吗？");
        pi.setOriginSenderName("张三");

        String result = pi.buildResumeContent("看到了，在共享文件夹里");

        assertTrue(result.startsWith("[pending_followup_dm]"));
        assertTrue(result.contains("群聊原始消息"));
        assertTrue(result.contains("你看到那个文件了吗？"));
        assertTrue(result.contains("张三 的回答: 看到了，在共享文件夹里"));
        assertTrue(result.contains("请综合上述信息并回复群聊。"));
    }

    @Test
    void buildResumeContent_dmMode_nullSenderName_usesEmptyString() {
        PendingInteraction pi = newPendingInteraction("dm");
        pi.setOriginContent("content");
        pi.setQuestion("question?");
        pi.setOriginSenderName(null);

        String result = pi.buildResumeContent("answer");
        // null senderName → 空字符串
        assertTrue(result.contains(" 的回答: answer"));
    }

    // ── buildResumeContent (group mode) ────────────────

    @Test
    void buildResumeContent_groupMode_includesTargetUserAndQuestion() {
        PendingInteraction pi = newPendingInteraction("group");
        pi.setOriginContent("进行中的群请求");
        pi.setQuestion("请确认项目状态");
        pi.setTargetUserName("李四");

        String result = pi.buildResumeContent("项目已上线");

        assertTrue(result.startsWith("[pending_followup_group]"));
        assertTrue(result.contains("进行中的群请求"));
        assertTrue(result.contains("向目标用户 李四 提问: 请确认项目状态"));
        assertTrue(result.contains("该用户的回答: 项目已上线"));
        assertTrue(result.contains("请立即执行任务并回复群聊。"));
    }

    @Test
    void buildResumeContent_groupMode_nullTargetUser_usesEmptyString() {
        PendingInteraction pi = newPendingInteraction("group");
        pi.setOriginContent("content");
        pi.setQuestion("question");
        pi.setTargetUserName(null);

        String result = pi.buildResumeContent("answer");
        assertTrue(result.contains("向目标用户  提问: question"));
    }

    @Test
    void buildResumeContent_dmMode_structureVerification() {
        // 验证 dm 模式下的完整结构
        PendingInteraction pi = newPendingInteraction("dm");
        pi.setOriginContent("orig");
        pi.setQuestion("q?");
        pi.setOriginSenderName("sender");

        String result = pi.buildResumeContent("ans");

        String expected = "[pending_followup_dm] 原始群聊请求: orig\n"
                + "之前的问题: q?\n"
                + "sender 的回答: ans\n"
                + "请综合上述信息并回复群聊。";
        assertEquals(expected, result);
    }

    @Test
    void buildResumeContent_groupMode_structureVerification() {
        PendingInteraction pi = newPendingInteraction("group");
        pi.setOriginContent("orig");
        pi.setQuestion("q?");
        pi.setTargetUserName("target");

        String result = pi.buildResumeContent("ans");

        String expected = "[pending_followup_group] 进行中的群请求: orig\n"
                + "向目标用户 target 提问: q?\n"
                + "该用户的回答: ans\n"
                + "请立即执行任务并回复群聊。";
        assertEquals(expected, result);
    }

    /** 用 no-arg 构造函数创建 PendingInteraction 并设置 mode。 */
    private static PendingInteraction newPendingInteraction(String mode) {
        PendingInteraction pi = new PendingInteraction();
        pi.setMode(mode);
        return pi;
    }
}
