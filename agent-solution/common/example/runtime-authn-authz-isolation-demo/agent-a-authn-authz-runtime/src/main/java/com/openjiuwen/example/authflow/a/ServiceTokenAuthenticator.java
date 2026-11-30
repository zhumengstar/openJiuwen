/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.a;

import com.openjiuwen.example.authflow.common.DemoTokenService;
import com.openjiuwen.service.spec.security.AuthMaterial;
import com.openjiuwen.service.spec.security.ExternalAuthConfig;
import com.openjiuwen.service.spec.security.ExternalAuthenticationException;
import com.openjiuwen.service.spec.security.ExternalAuthenticator;
import com.openjiuwen.service.spec.security.ExternalTargetRef;

import java.util.Map;

/**
 * Supplies the agent-a service credential for outbound A2A calls, standing in for an
 * institutional OAuth client-credentials flow. The runtime merges the returned header
 * into every request sent to the target, authenticating the agent-to-agent channel.
 *
 * @since 2026-10-21
 */
public class ServiceTokenAuthenticator implements ExternalAuthenticator {
    /** Service subject this runtime authenticates as. */
    public static final String SERVICE_SUBJECT = "agent-a";

    private final DemoTokenService tokens;

    /**
     * Creates the authenticator.
     *
     * @param tokens token service minting the service token
     */
    public ServiceTokenAuthenticator(DemoTokenService tokens) {
        this.tokens = tokens;
    }

    @Override
    public AuthMaterial authenticate(ExternalTargetRef target, ExternalAuthConfig authConfig)
            throws ExternalAuthenticationException {
        if (!"A2A".equals(target.adapterType())) {
            return AuthMaterial.none();
        }
        try {
            return new AuthMaterial(
                    Map.of("Authorization", "Bearer " + tokens.issueServiceToken(SERVICE_SUBJECT)), Map.of(),
                    Map.of());
        } catch (IllegalStateException failure) {
            throw new ExternalAuthenticationException("Cannot mint agent-a service token", failure);
        }
    }
}
