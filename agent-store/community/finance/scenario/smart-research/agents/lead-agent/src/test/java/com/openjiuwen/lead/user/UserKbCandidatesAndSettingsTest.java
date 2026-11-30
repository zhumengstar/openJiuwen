/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import com.openjiuwen.lead.admin.config.SystemSettingEntity;
import com.openjiuwen.lead.admin.config.SystemSettingRepository;
import com.openjiuwen.lead.admin.knowledge.KbSettingsController;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry;
import com.openjiuwen.lead.admin.knowledge.RagConnectionEntity;
import com.openjiuwen.lead.admin.knowledge.RagConnectionRepository;
import com.openjiuwen.lead.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 公司库·会话级隔离 B1/B2 契约锁（2026-10）：
 * <ul>
 *   <li>GET /api/user/knowledge-bases/candidates——对话栏公司库选择器的候选端点，
 *       形状 {private:[], platform:[]}，项字段 name/routingName/docCount/provider
 *       （跨栈字段名=契约：dryrun/user 选择器按 routingName 回传 selectedKbName）。
 *       路由锁用纯反射（lead 无 MockMvc 基建，惯例同 QaCatalogControllerTest/#838）；
 *       链路用 Mockito（JwtAuthFilter 把 UserPrincipal 挂 request attribute，mock 请求属性即可注入）。</li>
 *   <li>GET/PUT /admin/kb-settings——admin 默认接入连接配置项的读写（键 userKbDefaultConnectionId）。</li>
 * </ul>
 */
class UserKbCandidatesAndSettingsTest {
    // ── B1: candidates 端点路由契约 ──
    @Test
    void routeContract_candidatesAndKbSettings() throws Exception {
        Class<?> ctrl = Class.forName("com.openjiuwen.lead.user.UserKbController");
        var rm = ctrl.getAnnotation(org.springframework.web.bind.annotation.RequestMapping.class);
        assertNotNull(rm, "缺类级 @RequestMapping");
        assertArrayEquals(new String[]{"/api/user/knowledge-bases"}, rm.value(), "类级路径契约被破坏");
        Method candidates = null;
        for (Method m : ctrl.getDeclaredMethods()) {
            if (m.getName().equals("candidates")) {
                candidates = m;
                break;
            }
        }
        assertNotNull(candidates, "缺 candidates 方法");
        var gm = candidates.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
        assertNotNull(gm, "candidates 缺 @GetMapping");
        assertArrayEquals(new String[]{"/candidates"}, gm.value(), "candidates 路径契约被破坏");

        Class<?> settings = Class.forName("com.openjiuwen.lead.admin.knowledge.KbSettingsController");
        var srm = settings.getAnnotation(org.springframework.web.bind.annotation.RequestMapping.class);
        assertArrayEquals(new String[]{"/admin/kb-settings"}, srm.value(), "kb-settings 类级路径契约被破坏");
    }

    // ── B1: candidates 分组形状（绕过 auth 的纯逻辑半边：直接验证候选视图构造） ──

    @Test
    void candidateGroupsPrefixAndConn() {
        // 两域数据：用户 1 个私有库 + 平台 2 库（1 挂连接 1 未挂）
        UserKnowledgeBaseEntity priv = new UserKnowledgeBaseEntity();
        priv.setName("A公司资料库");
        priv.setUserId("u1");
        priv.setRagConnectionId("rc-m");
        priv.setDocCount(3);
        UserKnowledgeBaseRepository repo = mock(UserKnowledgeBaseRepository.class);
        when(repo.findByUserIdAndStatus("u1", "active")).thenReturn(List.of(priv));

        KnowledgeBaseEntity kbLive = new KnowledgeBaseEntity();
        kbLive.setName("行业政策");
        kbLive.setRagConnectionId("rc-m");
        kbLive.setDocCount(5);
        KnowledgeBaseEntity kbNoConn = new KnowledgeBaseEntity();
        kbNoConn.setName("未挂连接库");   // registry 只缓存 active，但未挂连接的仍会出现 → 须过滤
        KnowledgeBaseRegistry registry = mock(KnowledgeBaseRegistry.class);
        when(registry.listAll()).thenReturn(List.of(kbLive, kbNoConn));

        RagConnectionRepository ragConnRepo = mock(RagConnectionRepository.class);
        RagConnectionEntity mineru = new RagConnectionEntity();
        mineru.setProvider("mineru");
        when(ragConnRepo.findById("rc-m")).thenReturn(Optional.of(mineru));

        UserKbController c = new UserKbController(repo, ragConnRepo,
                mock(com.openjiuwen.lead.admin.crypto.AesUtil.class),
                mock(SystemSettingRepository.class), registry);

        Map<String, Object> out = c.candidates(authedRequest("u1"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> privList = (List<Map<String, Object>>) out.get("private");
        assertEquals(1, privList.size());
        assertEquals("A公司资料库", privList.get(0).get("name"));
        assertEquals("user:A公司资料库", privList.get(0).get("routingName"),
                "私有库 routingName 必须带 user: 前缀（KB 路由名契约，selectedKbName 原样回传）");
        assertEquals("mineru", privList.get(0).get("provider"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> platList = (List<Map<String, Object>>) out.get("platform");
        assertEquals(1, platList.size(), "未挂连接的平台库不得出现在候选里（列出来必空召回）");
        assertEquals("行业政策", platList.get(0).get("name"));
        assertEquals("行业政策", platList.get(0).get("routingName"), "平台库 routingName=裸库名");
    }

    /**
     * 构造带 JWT principal 的请求 mock（JwtAuthFilter 解析后 setAttribute("userPrincipal")，AuthContext.current 读同一属性）。 
     *
     * @param userId 用户ID。
     * @return 返回处理结果。
     */
    private HttpServletRequest authedRequest(String userId) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getAttribute("userPrincipal")).thenReturn(new UserPrincipal(userId, "tester", "user"));
        return req;
    }

    // ── B2: kb-settings 读写语义（无 auth 依赖，直测） ──

    @Test
    void kbSettings_notConfigured_getReturnsNullField() {
        SystemSettingRepository settings = mock(SystemSettingRepository.class);
        when(settings.findById(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION))
                .thenReturn(Optional.empty());
        KbSettingsController c = new KbSettingsController(settings);

        Map<String, Object> out = c.get();
        assertNull(out.get(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION), "未配置返回 null（前端下拉显示「未配置」）");
    }

    @Test
    void kbSettings_saveAndClear() {
        SystemSettingRepository settings = mock(SystemSettingRepository.class);
        when(settings.findById(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION))
                .thenReturn(Optional.empty());   // save 是 mock，回读仍空 → 用 save 参数断言
        KbSettingsController c = new KbSettingsController(settings);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION, "demo_rc_0001");
        c.save(body);

        org.mockito.ArgumentCaptor<SystemSettingEntity> captor =
                org.mockito.ArgumentCaptor.forClass(SystemSettingEntity.class);
        org.mockito.Mockito.verify(settings).save(captor.capture());
        assertEquals("demo_rc_0001", captor.getValue().getValue());
        assertEquals(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION, captor.getValue().getId());

        // 清除：null 值 → deleteById
        Map<String, Object> clear = new LinkedHashMap<>();
        clear.put(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION, null);
        c.save(clear);
        org.mockito.Mockito.verify(settings).deleteById(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION);
    }

    @Test
    void kbSettings_keyOutsideWhitelist_notPersisted() {
        SystemSettingRepository settings = mock(SystemSettingRepository.class);
        KbSettingsController c = new KbSettingsController(settings);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("somethingElse", "x");
        Map<String, Object> out = c.save(body);

        org.mockito.Mockito.verify(settings, org.mockito.Mockito.never()).save(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(settings, org.mockito.Mockito.never()).deleteById(
                org.mockito.ArgumentMatchers.anyString());
        assertTrue(out.containsKey(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION), "响应恒含设置键（前端回显）");
    }
}
