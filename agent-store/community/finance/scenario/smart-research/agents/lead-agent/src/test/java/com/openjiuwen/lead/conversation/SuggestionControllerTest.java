/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import com.openjiuwen.lead.llm.LlmClient;
import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.lead.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SuggestionController 红绿锁（spec《闲时联想建议通道》§6 后端四用例 + prompt 拼装单测）。
 *
 * <p>锁三件事：①纯增强——LLM 异常/解析烂也 200 空数组（前端零错误分支可写）；
 * ②越权守卫——他人会话 404、admin 旁路（差分防假绿）；
 * ③省 token——历史不足一轮不调 LLM；拼装——最近 8 条窗口 + 每条 300 字截断。
 * mock ConversationService/LlmClient 解耦依赖，守卫与 controller 共享同一 mock service。
 */
class SuggestionControllerTest {
    private static final String CONV = "t_sugg1";
    private static final String OWNER = "u_owner";
    private static final String ATTACKER = "u_attacker";
    private static final String PRINCIPAL_ATTR = "userPrincipal";

    private static MockHttpServletRequest reqOf(String userId, String roleId) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(PRINCIPAL_ATTR, new UserPrincipal(userId, userId, roleId));
        return req;
    }

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        m.put("agent", null);
        m.put("ts", System.currentTimeMillis());
        return m;
    }

    /**
     * 会话视图（controller 经 get() 拿 agent_name + messages 一并取，单次读库）。 
     *
     * @param msgs 消息。
     * @return 返回处理结果。
     */
    private static Map<String, Object> convOf(List<Map<String, Object>> msgs) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", CONV);
        c.put("agent_name", "测试报告助手");
        c.put("messages", msgs);
        return c;
    }

    private static SuggestionController controllerOn(ConversationService svc, LlmClient llm) {
        when(svc.ownerOf(CONV)).thenReturn(Optional.of(OWNER));   // 守卫属主源
        return new SuggestionController(svc, llm, new SessionOwnershipGuard(svc));
    }

    @Test
    void normal_llmWithCodeFence_stripsFenceReturnsThree() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(List.of(
                msg("user", "帮我写一份示例生物医药公司的投资价值报告"),
                msg("assistant", "好的，报告已完成，共 6 章。")))));
        when(llm.chat(anyString(), anyString(), anyDouble())).thenReturn(java.util.Optional.of(
                "```json\n[\"示例生物医药公司的主营业务是什么？\",\"盈利能力怎么样？\",\"主要风险有哪些？\"]\n```"));
        SuggestionController c = controllerOn(svc, llm);

        ResponseEntity<Map<String, Object>> resp = c.suggest(CONV, reqOf(OWNER, "user"));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        List<String> out = (List<String>) resp.getBody().get("suggestions");
        assertEquals(List.of("示例生物医药公司的主营业务是什么？", "盈利能力怎么样？", "主要风险有哪些？"), out,
                "code fence 剥壳 + JSON 解析 + 去空去重");
    }

    @Test
    void llmUnavailable_returns200EmptyNot500() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(List.of(
                msg("user", "写一份测试报告"),
                msg("assistant", "已完成。")))));
        // LlmClient 自身已内部降级：调用失败只返回 Optional.empty，不向调用方抛异常
        when(llm.chat(anyString(), anyString(), anyDouble())).thenReturn(Optional.empty());
        SuggestionController c = controllerOn(svc, llm);

        ResponseEntity<Map<String, Object>> resp = assertDoesNotThrow(
                () -> c.suggest(CONV, reqOf(OWNER, "user")),
                "纯增强通道：LLM 挂了也绝不能 500");

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        List<String> out = (List<String>) resp.getBody().get("suggestions");
        assertTrue(out.isEmpty(), "LLM 不可用回落空数组");
    }

    @Test
    void unauthorized_othersConversation404_adminBypass200() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(List.of(
                msg("user", "写一份报告"),
                msg("assistant", "已完成。")))));
        when(llm.chat(anyString(), anyString(), anyDouble())).thenReturn(java.util.Optional.of("[\"问句一？\",\"问句二？\"]"));
        SuggestionController c = controllerOn(svc, llm);

        // 攻击者（非属主非 admin）：404 不泄露存在性，且守卫先行（service/LLM 零触达）
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> c.suggest(CONV, reqOf(ATTACKER, "user")),
                "他人会话调联想端点必须被拒");
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        verify(svc, never()).get(CONV);
        verify(llm, never()).chat(anyString(), anyString(), anyDouble());

        // admin：合法跨用户（对话测试/后台），差分防假绿
        ResponseEntity<Map<String, Object>> resp = assertDoesNotThrow(
                () -> c.suggest(CONV, reqOf("admin1", "admin")));
        assertEquals(HttpStatus.OK, resp.getStatusCode());
    }

    @Test
    void historyLessThanOneTurn_skipsLlm_emptyArray() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(List.of(msg("user", "孤零零一条")))));
        SuggestionController c = controllerOn(svc, llm);

        ResponseEntity<Map<String, Object>> resp = c.suggest(CONV, reqOf(OWNER, "user"));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        List<String> out = (List<String>) resp.getBody().get("suggestions");
        assertTrue(out.isEmpty(), "历史 <2 条 → 不调 LLM 直接空数组（省 token）");
        verify(llm, never()).chat(anyString(), anyString(), anyDouble());
    }

    @Test
    void oneUserOneSystem_insufficientValidTurns_skipsLlm() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        // 总消息数 2 过旧闸（msgs.size()<2），但 user/assistant 仅 1 条——上下文只有一行
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(List.of(
                msg("user", "写一份报告"),
                msg("system", "内部工具事件不入上下文")))));
        SuggestionController c = controllerOn(svc, llm);

        ResponseEntity<Map<String, Object>> resp = c.suggest(CONV, reqOf(OWNER, "user"));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        List<String> out = (List<String>) resp.getBody().get("suggestions");
        assertTrue(out.isEmpty(), "总条数≥2 但有效轮次（user/assistant）=1 → 不调 LLM");
        verify(llm, never()).chat(anyString(), anyString(), anyDouble());
    }

    @Test
    void buildContext_last8WindowAnd300CharTruncation() {
        List<Map<String, Object>> msgs = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            msgs.add(msg("user", "第" + i + "条消息"));
        }
        String ctx = SuggestionController.buildContext("测试助手", msgs);

        assertFalse(ctx.contains("第1条消息"), "窗口外（第 1 条）不得进上下文");
        assertFalse(ctx.contains("第2条消息"), "窗口外（第 2 条）不得进上下文");
        assertTrue(ctx.contains("第3条消息"), "最近 8 条起算（第 3~10 条）");
        assertTrue(ctx.contains("第10条消息"));
        assertTrue(ctx.contains("【智能体】测试助手"), "智能体名进上下文");

        String longContent = "A".repeat(300) + "TAIL";
        String ctx2 = SuggestionController.buildContext("", List.of(msg("user", longContent)));
        assertFalse(ctx2.contains("TAIL"), "单条内容超 300 字截断");
        assertTrue(ctx2.contains("【最近对话】"), "空 agent 名省略智能体行但保留对话段");
    }

    @Test
    void parse_badOutputFallsBackToEmpty_dedupAtMostThree() {
        assertTrue(SuggestionController.parseSuggestions(null).isEmpty());
        assertTrue(SuggestionController.parseSuggestions("这不是 JSON").isEmpty());
        assertEquals(List.of("问句一？", "问句二？"),
                SuggestionController.parseSuggestions("[\"问句一？\",\"问句一？\",\"问句二？\"]"),
                "去重保序");
        assertEquals(3, SuggestionController.parseSuggestions(
                "[\"a？\",\"b？\",\"c？\",\"d？\"]").size(), "至多 3 条");
    }

    // ── C1 stage+exclusion 协议（spec《接下来行合并》v3 §3）──

    /**
     * 两轮有效对话 + LLM 恒返回空数组的 controller（过 spokenTurns 闸，chat 必被调）。 
     *
     * @param svc 服务。
     * @param llm LLM。
     * @return 返回处理结果。
     */
    private static SuggestionController wiredController(ConversationService svc, LlmClient llm) {
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(List.of(
                msg("user", "写一份示例生物医药公司的投资价值报告"),
                msg("assistant", "报告已完成，共 6 章。")))));
        when(llm.chat(anyString(), anyString(), anyDouble())).thenReturn(java.util.Optional.of("[]"));
        return controllerOn(svc, llm);
    }

    @Test
    void stageValidAddsRule6Section() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);
        MockHttpServletRequest req = reqOf(OWNER, "user");
        req.setContent("{\"stage\":\"rated\"}".getBytes(StandardCharsets.UTF_8));

        c.suggest(CONV, req);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> ctx = ArgumentCaptor.forClass(String.class);
        verify(llm).chat(sys.capture(), ctx.capture(), anyDouble());
        assertTrue(sys.getValue().contains("6. 结合【报告阶段】生成问句"), "stage 合法 → 系统词条件追加规则 6");
        assertFalse(sys.getValue().contains("5. 以下操作按钮"), "无 exclude 不追加规则 5");
        assertTrue(ctx.getValue().contains("【报告阶段】报告已完成质量评分"), "rated 引导语进上下文");
        assertTrue(ctx.getValue().contains("哪个维度拉分"), "引导语全文（非只段头）注入");
        int iAgent = ctx.getValue().indexOf("【智能体】");
        int iStage = ctx.getValue().indexOf("【报告阶段】");
        int iMsgs = ctx.getValue().indexOf("【最近对话】");
        assertTrue(iAgent >= 0 && iAgent < iStage && iStage < iMsgs, "段序：智能体→报告阶段→最近对话");
    }

    @Test
    void stageOutsideWhitelist_byteIdenticalToNoBody() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);

        MockHttpServletRequest hacked = reqOf(OWNER, "user");
        hacked.setContent("{\"stage\":\"hacked_stage\"}".getBytes(StandardCharsets.UTF_8));
        c.suggest(CONV, hacked);
        c.suggest(CONV, reqOf(OWNER, "user"));   // 无 body 对照

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> ctx = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).chat(sys.capture(), ctx.capture(), anyDouble());
        assertEquals(sys.getAllValues().get(0), sys.getAllValues().get(1), "白名单外 stage=无 stage：系统词逐字节同");
        assertEquals(ctx.getAllValues().get(0), ctx.getAllValues().get(1), "上下文逐字节同");
        assertFalse(ctx.getAllValues().get(0).contains("【报告阶段】"), "白名单外不注入状态段");
    }

    @Test
    void excludeAggFirst8Each30Chars() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);
        MockHttpServletRequest req = reqOf(OWNER, "user");
        // 12 个有效字符串项（首项 40 字）夹杂数字/对象/布尔——期望只收前 8 项、首项截 30 字
        req.setContent(("{\"exclude\":[\"" + "甲".repeat(40)
                + "\",123,{\"k\":1},true,\"动线2\",\"动线3\",\"动线4\",\"动线5\","
                + "\"动线6\",\"动线7\",\"动线8\",\"动线9\",\"动线10\",\"动线11\",\"动线12\"]}")
                .getBytes(StandardCharsets.UTF_8));

        c.suggest(CONV, req);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(llm).chat(sys.capture(), anyString(), anyDouble());
        String s = sys.getValue();
        assertTrue(s.contains("5. 以下操作按钮已经提供（如质检/优化/评分/修订/导出），不要建议这些动作本身，只生成其他方面的问句："),
                "规则 5 全文");
        assertTrue(s.contains("甲".repeat(30) + "…、动线2、动线3、动线4、动线5、动线6、动线7、动线8"),
                "顿号连接恰前 8 个有效项、首项截 30 字");
        assertFalse(s.contains("动线9"), "第 9 个有效项起截断");
        assertFalse(s.contains("甲".repeat(31)), "40 字原文不出现（截断至 30）");
        assertFalse(s.contains("123"), "数字项丢弃");
        assertFalse(s.contains("true"), "布尔/对象项丢弃");
    }

    @Test
    void defaultBodyPromptIdentical() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        List<Map<String, Object>> msgs = List.of(
                msg("user", "写一份报告"),
                msg("assistant", "已完成。"));
        when(svc.get(CONV)).thenReturn(Optional.of(convOf(msgs)));
        when(llm.chat(anyString(), anyString(), anyDouble())).thenReturn(java.util.Optional.of("[]"));
        SuggestionController c = controllerOn(svc, llm);

        c.suggest(CONV, reqOf(OWNER, "user"));   // 完全无 body（旧调用方形状）
        MockHttpServletRequest empty = reqOf(OWNER, "user");
        empty.setContent("{}".getBytes(StandardCharsets.UTF_8));   // 空对象：两键全缺省
        c.suggest(CONV, empty);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> ctx = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).chat(sys.capture(), ctx.capture(), anyDouble());
        assertEquals(SuggestionController.SYSTEM_PROMPT, sys.getAllValues().get(0),
                "缺省 body → 系统词=基座逐字节（规则 5/6 零追加）");
        assertEquals(SuggestionController.SYSTEM_PROMPT, sys.getAllValues().get(1), "空对象 {} 同缺省");
        assertEquals(SuggestionController.buildContext("测试报告助手", msgs), ctx.getAllValues().get(0),
                "上下文与旧两参签名输出逐字节一致（委托零漂移）");
        assertFalse(ctx.getAllValues().get(0).contains("【报告阶段】"), "无状态段");
    }

    @Test
    void badBody_badJsonAndNonObjectRoot_treatedAsNoBody() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);

        for (String bad : new String[]{"not json", "[1,2]", "null", ""}) {
            MockHttpServletRequest req = reqOf(OWNER, "user");
            req.setContent(bad.getBytes(StandardCharsets.UTF_8));
            ResponseEntity<Map<String, Object>> resp = c.suggest(CONV, req);
            assertEquals(HttpStatus.OK, resp.getStatusCode(), "烂 body（" + bad + "）恒 200 不 400/500");
        }

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(llm, times(4)).chat(sys.capture(), anyString(), anyDouble());
        for (String s : sys.getAllValues()) {
            assertEquals(SuggestionController.SYSTEM_PROMPT, s, "四形状全部退化=无 body 基座");
        }
    }

    // ── S4 handled 协议（spec《猜你想问消费处理状态》）──

    @Test
    void handledValidAddsRule7Top5() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);
        MockHttpServletRequest req = reqOf(OWNER, "user");
        // 7 个有效字符串项（首项 50 字）夹杂数字——期望只收前 5 项、首项截 40 字
        req.setContent(("{\"handled\":[\"" + "乙".repeat(50)
                + "\",123,\"已修正 F-1\",\"已忽略 F-2\",\"已修正 F-3\",\"已忽略 F-4\","
                + "\"已修正 F-5\",\"已忽略 F-6\"]}").getBytes(StandardCharsets.UTF_8));

        c.suggest(CONV, req);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(llm).chat(sys.capture(), anyString(), anyDouble());
        String s = sys.getValue();
        assertTrue(s.contains("7. 以下质检问题用户已处理（已修正或已忽略），不要再推荐围绕这些问题或其主题的问句："),
                "规则 7 全文");
        assertTrue(s.contains("乙".repeat(40) + "…、已修正 F-1、已忽略 F-2、已修正 F-3、已忽略 F-4"),
                "顿号连接恰前 5 个有效项、首项截 40 字");
        assertFalse(s.contains("已忽略 F-5"), "第 6 个有效项起截断");
        assertFalse(s.contains("乙".repeat(41)), "50 字原文不出现（截断至 40）");
        assertFalse(s.contains("123"), "数字项丢弃");
    }

    @Test
    void handledWithExcludeAndStage_rules5and6and7AllAttachedInOrder() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);
        MockHttpServletRequest req = reqOf(OWNER, "user");
        req.setContent("{\"exclude\":[\"评一下分\"],\"stage\":\"rated\",\"handled\":[\"已修正 F-1\"]}"
                .getBytes(StandardCharsets.UTF_8));

        c.suggest(CONV, req);

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(llm).chat(sys.capture(), anyString(), anyDouble());
        String s = sys.getValue();
        assertTrue(s.contains("5. 以下操作按钮已经提供"), "规则 5 在场");
        assertTrue(s.contains("6. 结合【报告阶段】生成问句"), "规则 6 在场");
        assertTrue(s.contains("7. 以下质检问题用户已处理"), "规则 7 在场");
        assertTrue(s.indexOf("5. 以下") < s.indexOf("6. 结合")
                && s.indexOf("6. 结合") < s.indexOf("7. 以下"), "规则序 5→6→7");
    }

    @Test
    void handledNonArray_byteIdenticalToNoBody() {
        ConversationService svc = mock(ConversationService.class);
        LlmClient llm = mock(LlmClient.class);
        SuggestionController c = wiredController(svc, llm);

        MockHttpServletRequest hacked = reqOf(OWNER, "user");
        hacked.setContent("{\"handled\":\"已修正 F-1\"}".getBytes(StandardCharsets.UTF_8));
        c.suggest(CONV, hacked);
        c.suggest(CONV, reqOf(OWNER, "user"));   // 无 body 对照

        ArgumentCaptor<String> sys = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).chat(sys.capture(), anyString(), anyDouble());
        assertEquals(sys.getAllValues().get(0), sys.getAllValues().get(1),
                "非数组 handled=无 handled：系统词逐字节同");
        assertEquals(SuggestionController.SYSTEM_PROMPT, sys.getAllValues().get(0), "退化基座逐字节");
    }
}
