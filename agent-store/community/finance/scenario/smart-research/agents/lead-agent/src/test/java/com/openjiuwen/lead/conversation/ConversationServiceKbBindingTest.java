/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 统一知识库多选——会话绑定读写红绿锁（2026-10-09，原公司库·会话级隔离 2026-10 演进）。
 * 契约（spec D2）：绑定集（selected_kb，JSON 数组串）随首条携带选库的消息落库（create）；
 * 已建未绑会话可补绑（bindSelectedKbIfAbsent fill-if-empty）；<b>已绑即锁</b>——
 * 后续任何传入（含 PUT update 带 selectedKb 键）一律忽略，换库组合=新开对话。
 */
class ConversationServiceKbBindingTest {
    private static ConversationService serviceWith(ConversationRepository repo) {
        return new ConversationService(repo,
                mock(com.openjiuwen.gateway.config.ModelConfigRepository.class));
    }

    @Test
    void create_withSelectedKb_persistsAndEchoes() {
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.save(any())).thenAnswer(inv -> {
            ConversationEntity saved = inv.getArgument(0);
            when(repo.findById(saved.getId())).thenReturn(Optional.of(saved));
            return saved;
        });
        ConversationService svc = serviceWith(repo);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", "t_kb1");
        body.put("userId", "u1");
        body.put("selectedKb", "[\"user:客户A资料库\",\"行业政策\"]");  // 统一多选存储形态（JSON 数组串）
        Map<String, Object> view = svc.create(body);

        assertEquals(java.util.List.of("user:客户A资料库", "行业政策"), view.get("selected_kb"),
                "create 落库的绑定集应在视图回显为数组（前端绑定 Tag 用；legacy 单值兼容为单元素数组）");
    }

    @Test
    void create_withoutSelectedKb_emptyArray() {
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.save(any())).thenAnswer(inv -> {
            ConversationEntity saved = inv.getArgument(0);
            when(repo.findById(saved.getId())).thenReturn(Optional.of(saved));
            return saved;
        });
        ConversationService svc = serviceWith(repo);

        Map<String, Object> view = svc.create(Map.of("id", "t_kb2", "userId", "u1"));
        assertEquals(java.util.List.of(), view.get("selected_kb"),
                "未勾任何库 = 空数组（视图恒为数组形态，前端 .length 判定免 null 守卫）");
    }

    @Test
    void bindSelectedKbIfAbsent_unboundSession_bindSucceeds() {
        ConversationEntity e = new ConversationEntity();
        e.setId("t_kb3");
        e.setUserId("u1");
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findById("t_kb3")).thenReturn(Optional.of(e));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        ConversationService svc = serviceWith(repo);

        assertTrue(svc.bindSelectedKbIfAbsent("t_kb3", "user:客户B资料库"),
                "闲聊几轮后才选库发首条写作指令的会话（已建未绑）应能补绑");
        assertEquals("user:客户B资料库", e.getSelectedKb());
        verify(repo).save(e);
    }

    @Test
    void bindSelectedKbIfAbsent_alreadyBound_noSwap() {
        // D2 核心：已绑会话再传选库一律忽略——同篇报告前后章必须检索同一组库
        ConversationEntity e = new ConversationEntity();
        e.setId("t_kb4");
        e.setUserId("u1");
        e.setSelectedKb("user:客户A资料库");
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findById("t_kb4")).thenReturn(Optional.of(e));
        ConversationService svc = serviceWith(repo);

        assertFalse(svc.bindSelectedKbIfAbsent("t_kb4", "user:客户C资料库"),
                "已绑会话的换库请求必须被拒（返回 false）");
        assertEquals("user:客户A资料库", e.getSelectedKb(), "绑定值不得被改写");
        verify(repo, never()).save(any());
    }

    @Test
    void bindSelectedKbIfAbsent_sessionMissingOrBlank_false() {
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findById("t_missing")).thenReturn(Optional.empty());
        ConversationService svc = serviceWith(repo);

        assertFalse(svc.bindSelectedKbIfAbsent("t_missing", "user:X"), "会话不存在由 create 路径负责，此处不建");
        assertFalse(svc.bindSelectedKbIfAbsent("t_kb5", "  "), "空值无绑定语义");
        assertFalse(svc.bindSelectedKbIfAbsent(null, "user:X"));
    }

    @Test
    void findSelectedKb_unboundAndMissing_nullSafe() {
        ConversationEntity bound = new ConversationEntity();
        bound.setId("t_bound");
        bound.setSelectedKb("行业政策库");
        ConversationEntity unbound = new ConversationEntity();
        unbound.setId("t_unbound");
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findById("t_bound")).thenReturn(Optional.of(bound));
        when(repo.findById("t_unbound")).thenReturn(Optional.of(unbound));
        when(repo.findById("t_missing")).thenReturn(Optional.empty());
        ConversationService svc = serviceWith(repo);

        assertEquals("行业政策库", svc.findSelectedKb("t_bound").orElse(null));
        assertTrue(svc.findSelectedKb("t_unbound").isEmpty(), "未绑定返回空 Optional（仅 def 库语义的判据）");
        assertTrue(svc.findSelectedKb("t_missing").isEmpty());
        assertTrue(svc.findSelectedKb(null).isEmpty());
    }

    @Test
    void update_withSelectedKbKey_ignored_noSwap() {
        // 绑定只经 ensureConversation 单通道（create/bindIfAbsent），PUT 改不了——前后端双保险的后端侧
        ConversationEntity e = new ConversationEntity();
        e.setId("t_kb6");
        e.setUserId("u1");
        e.setSelectedKb("user:客户A资料库");
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findById("t_kb6")).thenReturn(Optional.of(e));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        ConversationService svc = serviceWith(repo);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "新标题");
        body.put("selectedKb", "user:恶意换库");
        svc.update("t_kb6", body);

        assertEquals("user:客户A资料库", e.getSelectedKb(), "update 白名单不含 selectedKb——绑定不可经 PUT 改写");
        assertEquals("新标题", e.getTitle(), "同请求的其他合法字段照常更新");
    }
}
