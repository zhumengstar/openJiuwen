/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.harness.rails.security.PermissionInterruptRail;

/**
 * JiuWenSwarm Rails for DeepAgent integration.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.rails.__init__}.
 *
 * <p>This class is a re-export facade: it collects the public rail types that
 * consumers wire into a {@code DeepAgent}'s rail registry. Referencing the
 * types through this facade keeps import sites stable as the underlying
 * package layout evolves.
 *
 * <p><b>Note:</b> The tool-permission guardrail has been switched to the
 * openjiuwen implementation; the re-export of {@link PermissionInterruptRail}
 * here is kept for compatibility only.
 */
public final class Rails {

    /**
     * Re-exported rail types. Reference these constants to keep import sites
     * stable across package refactors.
     */
    public static final Class<PermissionInterruptRail> PERMISSION_INTERRUPT_RAIL = PermissionInterruptRail.class;
    public static final Class<AvatarPromptRail> AVATAR_PROMPT_RAIL = AvatarPromptRail.class;
    public static final Class<BrowserTaskPromptRail> BROWSER_TASK_PROMPT_RAIL = BrowserTaskPromptRail.class;
    public static final Class<ProjectMemoryRail> PROJECT_MEMORY_RAIL = ProjectMemoryRail.class;
    public static final Class<ResponsePromptRail> RESPONSE_PROMPT_RAIL = ResponsePromptRail.class;
    public static final Class<RuntimePromptRail> RUNTIME_PROMPT_RAIL = RuntimePromptRail.class;
    public static final Class<MultimodalImageRail> MULTIMODAL_IMAGE_RAIL = MultimodalImageRail.class;

    private Rails() {
    }
}
