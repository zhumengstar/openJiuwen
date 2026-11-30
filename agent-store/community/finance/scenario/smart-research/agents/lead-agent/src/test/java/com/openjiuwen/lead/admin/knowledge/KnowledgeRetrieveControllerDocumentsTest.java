/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.openjiuwen.lead.admin.crypto.AesUtil;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * documents 端点契约（admin 知识库文档管理，2026-10）。
 *
 * <p>{@code GET /registry/knowledge-bases/{name}/documents}——admin 知识库页「文档」Modal 的后端半边，
 * 响应形状与 /api/user/knowledge-bases/{id}/docs 对齐（docId/name/type/chunkCount/createdAt，
 * 跨栈字面量契约：两端点同一份字段名，前端 KnowledgeBase.tsx / userKb.ts 各自消费）。
 *
 * <p>路由锁用纯反射（lead 无 MockMvc 基建，惯例同 QaCatalogControllerTest）；
 * 链路用 Mockito（spring-boot-starter-test 自带）。字段映射的实数据形态由 live E2E 覆盖
 * （MinerU+ES 管线 2026-10-08 已全链验过 listDocuments），此处锁「不存在的 KB→空」
 * 与「挂 none 连接→Noop 空列表不炸」两条边界。
 */
class KnowledgeRetrieveControllerDocumentsTest {
    @Test
    void routeContract_classLevelPrefix_methodLevelDocumentsPath() throws Exception {
        Class<?> ctrl = Class.forName("com.openjiuwen.lead.admin.knowledge.KnowledgeRetrieveController");
        var rm = ctrl.getAnnotation(org.springframework.web.bind.annotation.RequestMapping.class);
        assertNotNull(rm, "缺类级 @RequestMapping");
        assertArrayEquals(new String[]{"/registry/knowledge-bases"}, rm.value(), "类级路径契约被破坏");
        Method handler = null;
        for (Method m : ctrl.getDeclaredMethods()) {
            if (m.getName().equals("listDocuments")) {
                handler = m;
                break;
            }
        }
        assertNotNull(handler, "缺 listDocuments 方法");
        var gm = handler.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
        assertNotNull(gm, "listDocuments 缺 @GetMapping");
        assertArrayEquals(new String[]{"/{name}/documents"}, gm.value(), "documents 路径契约被破坏");
    }

    @Test
    void kbMissing_returnsEmptyList() {
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        when(kbRepo.findAll()).thenReturn(List.of());
        KnowledgeRetrieveController c = newController(kbRepo, mock(RagConnectionRepository.class));

        List<Map<String, Object>> out = c.listDocuments("no-such-kb", 1, 50);

        assertTrue(out.isEmpty(), "KB 不存在应返回空列表");
    }

    @Test
    void noneConnectionAttached_noopEmptyList_chainDoesNotBreak() {
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setName("kb-none");
        kb.setExternalKbId("ns-1");
        kb.setRagConnectionId("rc-1");
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        when(kbRepo.findAll()).thenReturn(List.of(kb));

        RagConnectionEntity conn = new RagConnectionEntity();
        conn.setProvider("none");
        RagConnectionRepository ragConnRepo = mock(RagConnectionRepository.class);
        when(ragConnRepo.findById("rc-1")).thenReturn(Optional.of(conn));

        KnowledgeRetrieveController c = newController(kbRepo, ragConnRepo);

        List<Map<String, Object>> out = c.listDocuments("kb-none", 1, 50);

        assertTrue(out.isEmpty(), "Noop 连接应返回空列表且链路不抛");
    }

    private static KnowledgeRetrieveController newController(KnowledgeBaseRepository kbRepo,
                                                             RagConnectionRepository ragConnRepo) {
        AesUtil aes = mock(AesUtil.class);
        when(aes.decrypt(anyString())).thenReturn("k");
        return new KnowledgeRetrieveController(kbRepo, aes, mock(KnowledgeBaseRegistry.class),
                ragConnRepo, mock(com.openjiuwen.lead.user.UserKnowledgeBaseRepository.class));
    }
}
