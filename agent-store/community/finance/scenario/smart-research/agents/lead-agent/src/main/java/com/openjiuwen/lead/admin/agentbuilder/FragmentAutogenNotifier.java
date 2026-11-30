/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 碎片自动生成触发器（fragment-autogen C6，唯一 Java 改动，隔离设计）。
 * 
 * 发布（publish）成功后触发异步生成钩子（地址由配置项注入，默认关闭）。
 * 
 * 保障（对齐 SkillController.notifyAgents 先例）：
 *   - fire-and-forget：CompletableFuture 异步，发布响应零延迟
 *   - 全吞错：触发失败仅记 warn，绝不影响发布主链路
 *   - 配置开关：fragment.autogen.enabled=false（默认）即整体关闭，灰度无需改码；
 *     token 为空同样跳过（开发环境安全默认）
 * 
 * 触发时机（D18 afterCommit 语义）：
 *   publish 当前无类级 @Transactional（每个 JPA save 独立提交），Controller 返回点
 *   status='published' 已落库可见。此处若检测到活动事务同步（未来有人给 publish
 *   加类级事务）则注册 afterCommit 回调、等真正提交后再触发；无活动事务
 *   （registerSynchronization 会抛 IllegalStateException）则直接触发。
 *   两条路径都保证：脚本拿着 agentId 查库时定义必已 published 可见。
 *
 * @since v1.0.0
 */
@Component
public class FragmentAutogenNotifier {
    private static final Logger log = LoggerFactory.getLogger(FragmentAutogenNotifier.class);

    private final RestTemplate rest = new RestTemplate();

    @Value("${fragment.autogen.enabled:false}")
    private boolean isEnabled;

    @Value("${fragment.autogen.url:http://localhost:9000/hooks/gen-fragment}")
    private String url;

    @Value("${fragment.autogen.token:}")
    private String token;

    /**
     * 发布成功后触发碎片生成。agentId 取自发布返回 entity，defHash = sha1(definitionJson) 前 12
     * （供生成脚本幂等比对：库中哈希与 payload 不一致说明是过期触发，跳过由 cron 兜底）。 
     *
     * @param agentId 智能体ID。
     * @param definitionJson 定义JSON。
     */
    public void notifyPublished(String agentId, String definitionJson) {
        if (!isEnabled) {
            return;
        }
        if (token == null || token.isBlank()) {
            log.warn("fragment autogen enabled but token empty, skip (agentId={})", agentId);
            return;
        }
        if (agentId == null || agentId.isBlank() || definitionJson == null) {
            return;
        }
        String defHash = sha1Hex(definitionJson).substring(0, 12);
        // 见类注释：有活动事务 → afterCommit；无事务（publish 现状）→ 直接触发（数据已落库）
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    doPost(agentId, defHash);
                }
            });
        } else {
            doPost(agentId, defHash);
        }
    }

    private void doPost(String agentId, String defHash) {
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("agentId", agentId);
                body.put("defHash", defHash);
                HttpHeaders h = new HttpHeaders();
                h.setContentType(MediaType.APPLICATION_JSON);
                h.set("X-Fragment-Token", token);
                rest.postForEntity(url, new HttpEntity<>(body, h), String.class);
                log.info("fragment autogen triggered: agentId={}, defHash={}", agentId, defHash);
            } catch (RestClientException e) {
                // 吞错仅记 warn：RestTemplate HTTP 触发失败（异常族为 RestClientException）绝不影响发布（cron 15 分钟全量兜底会补上）
                log.warn("fragment autogen trigger failed (agentId={}): {}", agentId, e.getMessage());
            }
        });
    }

    private static String sha1Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
