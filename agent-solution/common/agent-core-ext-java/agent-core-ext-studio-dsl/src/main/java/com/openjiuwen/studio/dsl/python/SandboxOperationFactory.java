/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.core.sysop.BaseCodeOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;

import java.util.LinkedHashMap;

/**
 * Builds one sandbox code operation per isolation identity.
 *
 * @since 2026-10-30
 */
final class SandboxOperationFactory {
    static final String SYSTEM_IDENTITY = "";
    private static final String CARD_ID_PREFIX = "studio-dsl-sandbox-";
    private static final int CARD_ID_LIMIT = 64;

    private SandboxOperationFactory() {
    }

    static String identity(SandboxSettings settings, String tenantId) {
        if (settings.customId() != null && !settings.customId().isBlank()) {
            return settings.customId();
        }
        return tenantId == null ? SYSTEM_IDENTITY : tenantId.trim();
    }

    static SysOperationCard card(SandboxSettings settings, String identity) {
        String resolvedIdentity = settings.customId() != null && !settings.customId().isBlank()
                ? settings.customId()
                : identity;
        ContainerScope scope = settings.containerScope();
        String customId = resolvedIdentity;
        if (scope == ContainerScope.CUSTOM && (customId == null || customId.isBlank())) {
            scope = ContainerScope.SYSTEM;
            customId = null;
        }
        if (scope == ContainerScope.SYSTEM) {
            customId = null;
        }
        SandboxIsolationConfig isolation = SandboxIsolationConfig.builder()
                .containerScope(scope)
                .customId(customId)
                .prefix(settings.prefix())
                .build();
        SandboxLauncherConfig launcher = SandboxLauncherConfig.builder()
                .launcherType(settings.launcherType())
                .gatewayUrl(settings.server())
                .baseUrl(settings.server())
                .sandboxType(settings.sandboxType())
                .idleTtlSeconds(settings.idleTtlSeconds())
                .extraParams(new LinkedHashMap<>(settings.extraParams()))
                .build();
        SandboxGatewayConfig gateway = SandboxGatewayConfig.builder()
                .isolation(isolation)
                .launcherConfig(launcher)
                .timeoutSeconds(settings.timeoutSeconds())
                .authHeaders(new LinkedHashMap<>(settings.authHeaders()))
                .gatewayUrl(settings.server())
                .build();
        return SysOperationCard.builder()
                .id(CARD_ID_PREFIX + safeId(resolvedIdentity))
                .mode(OperationMode.SANDBOX)
                .gatewayConfig(gateway)
                .build();
    }

    static SandboxCodeClient client(SandboxSettings settings, String identity) {
        BaseCodeOperation code = new SysOperation(card(settings, identity)).code();
        return new SysOperationSandboxCodeClient(code);
    }

    static String safeId(String identity) {
        String value = identity == null || identity.isBlank() ? "system" : identity.trim();
        String sanitized = value.replaceAll("[^a-zA-Z0-9._-]", "_");
        return sanitized.length() > CARD_ID_LIMIT ? sanitized.substring(0, CARD_ID_LIMIT) : sanitized;
    }
}
