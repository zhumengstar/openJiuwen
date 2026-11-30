/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import java.util.concurrent.CompletableFuture;

/** Unified asynchronous credential authenticator. */
@FunctionalInterface
public interface CredentialAuthenticator {
    CompletableFuture<AuthResult> authenticate(AuthContext context);
}
