/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * Generic framework that connects agent-core-java sandbox operations to already-running external sandboxes.
 *
 * <p>A sandbox integrator implements one {@link com.openjiuwen.agents.sandbox.spi.SandboxConnector}
 * (command execution is mandatory, file and code capabilities are optional) and registers its
 * {@link com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory}. The framework supplies the core
 * providers, a connect-only launcher ({@code launcher_type=connect}) and shell-based fallbacks for the
 * capabilities a connector does not declare.</p>
 *
 * @since 0.1.3
 */
package com.openjiuwen.agents.sandbox;
