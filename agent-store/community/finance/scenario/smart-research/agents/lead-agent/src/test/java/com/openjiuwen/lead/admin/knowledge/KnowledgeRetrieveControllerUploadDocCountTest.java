/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.openjiuwen.framework.retrieval.RagClient;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.user.UserKnowledgeBaseEntity;
import com.openjiuwen.lead.user.UserKnowledgeBaseRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * upload 端点 docCount 递增契约（2026-10-09）。
 *
 * <p>背景：admin 知识库列表「文档数」直读 knowledge_base 表 doc_count 列，而 admin 侧上传
 * （POST /registry/knowledge-bases/{name}/upload）此前上传成功后不递增——三个存量文档
 * 列表全显示 0。用户侧 UserKbController.upload 有递增先例
 * （{@code setDocCount(+1); save()}），本修复对齐。
 *
 * <p>分支锁：成功→递增落库；失败→不动；user: 前缀→不落公共表（计数由用户侧端点维护，
 * 且适配实体无 id，save 会出脏记录）；KB 不存在→ok=false。
 *
 * <p>Mockito 直调 + 匿名子类覆写包内可见 createRagClient 注入 mock RagClient
 * （lead 无 MockMvc/mockStatic 基建，惯例同 KnowledgeRetrieveControllerDocumentsTest）。
 */
class KnowledgeRetrieveControllerUploadDocCountTest {
    @Test
    void publicKbUploadSuccess_docCountIncrementedAndPersisted() throws IOException {
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId("kb-1");
        kb.setName("示例");
        kb.setExternalKbId("co_11");
        kb.setRagConnectionId("rc-1");
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        when(kbRepo.findAll()).thenReturn(List.of(kb));

        RagClient rag = mock(RagClient.class);
        when(rag.uploadDocument(eq("co_11"), eq("招股书.pdf"), any(byte[].class)))
                .thenReturn(new RagClient.RagUploadResult(true, "co_11/招股书.pdf", "ok"));

        KnowledgeRetrieveController c = newController(kbRepo, mock(UserKnowledgeBaseRepository.class), rag);
        Map<String, Object> resp = c.upload("示例", file("招股书.pdf"));

        assertEquals(true, resp.get("ok"));
        assertEquals(1, kb.getDocCount(), "上传成功后 docCount 应 0→1");
        verify(kbRepo).save(kb);
    }

    @Test
    void uploadFailure_docCountUnchangedNotPersisted() throws IOException {
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId("kb-1");
        kb.setName("示例");
        kb.setExternalKbId("co_11");
        kb.setRagConnectionId("rc-1");
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        when(kbRepo.findAll()).thenReturn(List.of(kb));

        RagClient rag = mock(RagClient.class);
        when(rag.uploadDocument(eq("co_11"), anyString(), any(byte[].class)))
                .thenReturn(new RagClient.RagUploadResult(false, null, "解析失败"));

        KnowledgeRetrieveController c = newController(kbRepo, mock(UserKnowledgeBaseRepository.class), rag);
        Map<String, Object> resp = c.upload("示例", file("招股书.pdf"));

        assertEquals(false, resp.get("ok"));
        assertEquals(0, kb.getDocCount(), "上传失败 docCount 不应动");
        verify(kbRepo, never()).save(any());
    }

    @Test
    void userKbUploadSuccess_notPersistedToPublicTableToAvoidDirtyRecord() throws IOException {
        UserKnowledgeBaseEntity ukb = new UserKnowledgeBaseEntity();
        ukb.setName("我的库");
        ukb.setExternalKbId("u-ns");
        ukb.setRagConnectionId("rc-1");
        UserKnowledgeBaseRepository userKbRepo = mock(UserKnowledgeBaseRepository.class);
        when(userKbRepo.findByNameAndStatus("我的库", "active")).thenReturn(ukb);

        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        when(kbRepo.findAll()).thenReturn(List.of());

        RagClient rag = mock(RagClient.class);
        when(rag.uploadDocument(eq("u-ns"), anyString(), any(byte[].class)))
                .thenReturn(new RagClient.RagUploadResult(true, "d-1", "ok"));

        KnowledgeRetrieveController c = newController(kbRepo, userKbRepo, rag);
        Map<String, Object> resp = c.upload("user:我的库", file("a.pdf"));

        assertEquals(true, resp.get("ok"), "上传本身应成功");
        // user: 前缀的适配实体无 id，save 落公共表会出脏记录
        verify(kbRepo, never()).save(any());
    }

    @Test
    void kbMissing_okFalse() throws IOException {
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        when(kbRepo.findAll()).thenReturn(List.of());

        KnowledgeRetrieveController c = newController(kbRepo, mock(UserKnowledgeBaseRepository.class),
                mock(RagClient.class));
        Map<String, Object> resp = c.upload("no-such-kb", file("a.pdf"));

        assertTrue(resp.get("ok") instanceof Boolean isBool && !isBool, "KB 不存在应 ok=false");
    }

    /**
     * 构造覆写 createRagClient 的 controller（包内可见方法，测试注入口）。 
     *
     * @param kbRepo 知识库仓库。
     * @param userKbRepo 用户知识库仓库。
     * @param client 客户端。
     * @return 返回新控制器的结果。
     */
    private static KnowledgeRetrieveController newController(KnowledgeBaseRepository kbRepo,
                                                             UserKnowledgeBaseRepository userKbRepo,
                                                             RagClient client) {
        AesUtil aes = mock(AesUtil.class);
        when(aes.decrypt(anyString())).thenReturn("k");
        return new KnowledgeRetrieveController(kbRepo, aes, mock(KnowledgeBaseRegistry.class),
                mock(RagConnectionRepository.class), userKbRepo) {
            @Override
            RagClient createRagClient(KnowledgeBaseEntity kb) {
                return client;
            }
        };
    }

    private static MultipartFile file(String name) throws IOException {
        MultipartFile f = mock(MultipartFile.class);
        when(f.getOriginalFilename()).thenReturn(name);
        when(f.getBytes()).thenReturn(new byte[]{1, 2, 3});
        return f;
    }
}
