/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.openjiuwen.lead.admin.config.SystemSettingEntity;
import com.openjiuwen.lead.admin.config.SystemSettingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 知识库管理设置 Controller（/admin/kb-settings）——admin 系统设置页的 KB 接入配置项。
 * 
 * <p>当前唯一键：{@code userKbDefaultConnectionId}（用户新建私有库的默认 RAG 接入连接，
 * 公司库·会话级隔离 2026-10）。配置值=rag_connection.id；配置的连接失效（删/停用）时
 * 用户侧自动回落内置优先级（fastgpt→mineru，见 UserKbController.pickDefaultConnection），
 * 所以这里只做存取不做引用完整性校验（连接被删后设置成悬挂值也无害）。
 * 
 * <ul>
 *   <li>{@code GET /admin/kb-settings} → {userKbDefaultConnectionId: "rc_xxx"|null}</li>
 *   <li>{@code PUT /admin/kb-settings} body 同上；null/空串=清除配置（回到内置优先级）</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/admin/kb-settings")
public class KbSettingsController {
    /** 用户库默认接入连接设置键（UserKbController 建库时读，配置优先于内置 fastgpt→mineru 优先级）。 */
    public static final String KEY_USER_KB_DEFAULT_CONNECTION = "userKbDefaultConnectionId";
    private static final Logger log = LoggerFactory.getLogger(KbSettingsController.class);

    private final SystemSettingRepository settings;

    public KbSettingsController(SystemSettingRepository settings) {
        this.settings = settings;
    }

    /**
     * 读设置（未配置返回 null 字段）。 
     *
     * @return 返回获取的结果。
     */
    @GetMapping
    public Map<String, Object> get() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put(KEY_USER_KB_DEFAULT_CONNECTION, readSetting());
        return resp;
    }

    /**
     * 存设置（部分更新语义：只认白名单键；null/空白=清除）。 
     *
     * @param body 请求体。
     * @return 返回保存的结果。
     */
    @PutMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body) {
        if (body != null && body.containsKey(KEY_USER_KB_DEFAULT_CONNECTION)) {
            String raw = str(body.get(KEY_USER_KB_DEFAULT_CONNECTION)).orElse(null);
            String value = raw == null || raw.isBlank() ? null : raw.trim();
            if (value == null) {
                settings.deleteById(KEY_USER_KB_DEFAULT_CONNECTION);
                log.info("KB settings: {} cleared (fall back to built-in priority)", KEY_USER_KB_DEFAULT_CONNECTION);
            } else {
                SystemSettingEntity e = new SystemSettingEntity();
                e.setId(KEY_USER_KB_DEFAULT_CONNECTION);
                e.setValue(value);
                settings.save(e);
                log.info("KB settings: {} = {}", KEY_USER_KB_DEFAULT_CONNECTION, value);
            }
        }
        return get();
    }

    /**
     * 宽容读值（不存在/空白 → null）。 
     *
     * @return 返回处理结果。
     */
    private String readSetting() {
        return settings.findById(KEY_USER_KB_DEFAULT_CONNECTION)
                .map(SystemSettingEntity::getValue)
                .filter(v -> v != null && !v.isBlank()).orElse(null);
    }

    private Optional<String> str(Object o) {
        return o == null ? Optional.empty() : Optional.of(String.valueOf(o));
    }
}
