/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.lifecycle;

import com.openjiuwen.edp.sandbox.SandboxWorkspaceDeployer;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.LifecycleHook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * EDPA 沙箱生命周期回调（单例）。
 *
 * <p>事件分派：after_create / after_recreate 定向重部署工作区资产（归属判定：
 * ThreadLocal → stale_sandbox_id 反查 → 单实例默认），after_delete 清理旧映射，
 * 其余事件观测日志。onEvent 全量自捕获（core helper 侧事件回调无异常隔离，
 * 异常外泄会中断沙箱重建主流程），重复事件按 (event, sandbox_id) 去重。</p>
 *
 * @since 2026-09-17
 */
public class EdpSandboxLifecycleHook implements LifecycleHook {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpSandboxLifecycleHook.class);

    /**
     * 参与去重键的事件名（清理沙箱时联动移除对应去重记录，防止表无界增长）。
     */
    private static final List<String> DEDUP_EVENT_NAMES = List.of("after_create", "after_recreate", "before_recreate",
            "after_delete");

    private final SandboxWorkspaceRegistry registry;

    private final ConcurrentHashMap<String, Boolean> seenEvents = new ConcurrentHashMap<>();

    /**
     * 构造生命周期回调。
     *
     * @param registry 工作区注册表（归属路由与映射清理）
     */
    public EdpSandboxLifecycleHook(SandboxWorkspaceRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void onEvent(String eventName, Map<String, Object> context) {
        try {
            dispatch(eventName, context);
        } catch (RuntimeException | Error e) {
            LOGGER.warn("[EDP-SANDBOX-HOOK] lifecycle event handling failed, event={}", eventName, e);
        }
    }

    private void dispatch(String eventName, Map<String, Object> context) {
        String sandboxId = str(context.get("sandbox_id")).orElse(null);
        if (isDuplicate(eventName, sandboxId, context)) {
            LOGGER.debug("[EDP-SANDBOX-HOOK] duplicate event ignored: {}, sandboxId={}", eventName, sandboxId);
            return;
        }
        switch (eventName) {
            case "after_create", "after_recreate" -> deployWorkspace(eventName, context, sandboxId);
            case "after_delete" -> evictMappings(context, sandboxId);
            case "before_create" -> LOGGER.info("[EDP-SANDBOX-HOOK] creating sandbox, reason={}",
                    context.get("reason"));
            case "before_recreate" -> LOGGER.warn("[EDP-SANDBOX-HOOK] sandbox lost, staleSandboxId={}",
                    context.get("stale_sandbox_id"));
            case "before_delete" -> LOGGER.info("[EDP-SANDBOX-HOOK] deleting sandboxes, reason={}, baseUrl={}",
                    context.get("reason"), context.get("base_url"));
            default -> LOGGER.debug("[EDP-SANDBOX-HOOK] unhandled event: {}", eventName);
        }
    }

    /**
     * 判断事件是否为重复触发。
     *
     * <p>仅对携带稳定标识（sandbox_id，或 before_recreate 的 stale_sandbox_id）
     * 的事件去重；批量删除（deleted_sandbox_ids）与无标识的观测类事件不去重，
     * 交由清理/观测逻辑自身的幂等性保证正确性，避免去重键退化导致事件被误跳过。</p>
     *
     * @param eventName 事件名
     * @param sandboxId 沙箱实例 id（可 null）
     * @param context   事件上下文
     * @return 重复触发返回 true；首次触发或无稳定标识返回 false
     */
    private boolean isDuplicate(String eventName, String sandboxId, Map<String, Object> context) {
        String dedupId = sandboxId != null ? sandboxId : str(context.get("stale_sandbox_id")).orElse(null);
        if (dedupId == null) {
            return false;
        }
        return seenEvents.putIfAbsent(eventName + ":" + dedupId, Boolean.TRUE) != null;
    }

    private void deployWorkspace(String eventName, Map<String, Object> context, String sandboxId) {
        if (sandboxId == null || sandboxId.isEmpty()) {
            LOGGER.warn("[EDP-SANDBOX-HOOK] {} event without sandbox_id, skip deploy", eventName);
            return;
        }
        String instance = resolveInstance(context);
        if (instance == null) {
            LOGGER.warn("[EDP-SANDBOX-HOOK] {} event instance unresolved, skip deploy, sandboxId={}", eventName,
                    sandboxId);
            return;
        }
        Optional<SandboxWorkspaceDeployer> deployer = registry.deployer(instance);
        if (deployer.isEmpty()) {
            LOGGER.warn("[EDP-SANDBOX-HOOK] no deployer registered for instance {}, skip deploy, sandboxId={}",
                    instance, sandboxId);
            return;
        }
        boolean deployed = deployer.get().deployTo(sandboxId, eventName);
        if (deployed) {
            registry.recordSandbox(sandboxId, instance);
        }
    }

    private String resolveInstance(Map<String, Object> context) {
        String attributed = registry.currentAttribution();
        if (attributed != null) {
            return attributed;
        }
        Optional<String> bySandbox = str(context.get("stale_sandbox_id"))
                .flatMap(registry::resolveInstanceBySandboxId);
        return bySandbox.orElseGet(() -> registry.soleInstance().orElse(null));
    }

    private void evictMappings(Map<String, Object> context, String sandboxId) {
        if (sandboxId != null && !sandboxId.isEmpty()) {
            forgetSandbox(sandboxId);
        }
        Object deletedIds = context.get("deleted_sandbox_ids");
        if (deletedIds instanceof List<?> ids) {
            for (Object id : ids) {
                forgetSandbox(String.valueOf(id));
            }
        }
        LOGGER.info("[EDP-SANDBOX-HOOK] sandbox deleted, sandboxId={}", sandboxId);
    }

    /**
     * 清理单个沙箱的全部联动状态（幂等）。
     *
     * <p>after_delete 事件调用：清理 sandbox↔instance 映射、部署器的已部署记录
     * 与本表的去重记录，使三张表随沙箱删除收敛，防止长期运行无界增长。</p>
     *
     * @param sandboxId 被删除的沙箱实例 id
     */
    private void forgetSandbox(String sandboxId) {
        Optional<String> instance = registry.resolveInstanceBySandboxId(sandboxId);
        registry.evictSandbox(sandboxId);
        instance.flatMap(registry::deployer).ifPresent(deployer -> deployer.forget(sandboxId));
        for (String eventName : DEDUP_EVENT_NAMES) {
            seenEvents.remove(eventName + ":" + sandboxId);
        }
    }

    private Optional<String> str(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }
}
