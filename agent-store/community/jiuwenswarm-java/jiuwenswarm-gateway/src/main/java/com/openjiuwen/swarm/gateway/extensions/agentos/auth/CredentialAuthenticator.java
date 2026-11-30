/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

import java.util.concurrent.CompletableFuture;

/**
 * Abstract interface for unified authentication and credential management.
 *
 * <p>Mirrors Python's {@code CredentialAuthenticator} ABC in
 * {@code extensions/agentos/auth/credential_authenticator.py}.
 *
 * @since 0.2.0
 */
public interface CredentialAuthenticator {

    /**
     * Authenticate user identity, return {@link AuthResult}.
     *
     * @param context authentication context
     * @return auth result future
     */
    CompletableFuture<AuthResult> authenticate(AuthContext context);
}
