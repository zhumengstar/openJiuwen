/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * SkillHub 同步管理接口（FEAT-072）。
 *
 * <p>{@code POST /manage/skillhub/sync} 异步受理一次同步并返回 {@code 202 + syncId + instanceId}；
 * 已有任务在跑返回 409，统一冷却返回 429 并带 {@code Retry-After}，未就绪或投递失败返回 503。
 * {@code GET /manage/skillhub/report} 只读当前任务与最近一次完成结果，不调用 Hub、不触发同步，
 * 无记录返回 404。</p>
 *
 * <p>两个端点都要求管理令牌，比较使用常量时间算法；令牌缺失或不匹配一律 401，报告与日志不回显
 * 任何凭据。管理密文为空或无解密器时本控制器不装配。</p>
 *
 * @since 2026-10-20
 */
@RestController
@RequestMapping("/manage/skillhub")
public final class SkillSyncController {
    private static final String ADMIN_HEADER = "X-SkillHub-Admin-Token";

    private final SkillSyncService service;
    private final byte[] adminToken;

    public SkillSyncController(SkillSyncService service, String adminToken) {
        this.service = service;
        this.adminToken = adminToken.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Accept one asynchronous synchronization round.
     *
     * @param token the admin token supplied by the caller; may be absent
     * @return {@code 202} accepted, {@code 401} unauthorized, {@code 409} already running,
     *         {@code 429} cooling down, or {@code 503} not ready / rejected
     */
    @PostMapping("/sync")
    public ResponseEntity<?> sync(@RequestHeader(value = ADMIN_HEADER, required = false) String token) {
        if (!isAuthorized(token)) {
            return ResponseEntity.status(401).body(Map.of("reason", "UNAUTHORIZED"));
        }
        SkillSyncService.RequestResult request = service.requestSync(SkillSyncService.TriggerSource.MANUAL);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(request.status());
        if (request.status() == 429) {
            response.header("Retry-After", Long.toString(request.retryAfterSeconds()));
        }
        return response.body(request);
    }

    /**
     * Read the running task and the last completed result without touching the hub.
     *
     * @param token the admin token supplied by the caller; may be absent
     * @return {@code 200} with the report, {@code 401} unauthorized, or {@code 404} when no record exists
     */
    @GetMapping("/report")
    public ResponseEntity<?> report(@RequestHeader(value = ADMIN_HEADER, required = false) String token) {
        if (!isAuthorized(token)) {
            return ResponseEntity.status(401).body(Map.of("reason", "UNAUTHORIZED"));
        }
        SkillSyncService.ReportView view = service.report();
        if (view.running() == null && view.lastCompleted() == null) {
            return ResponseEntity.status(404).body(Map.of("reason", "NO_SYNC_RECORD"));
        }
        return ResponseEntity.ok(view);
    }

    private boolean isAuthorized(String supplied) {
        byte[] candidate = (supplied == null ? "" : supplied).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(adminToken, candidate);
    }
}
