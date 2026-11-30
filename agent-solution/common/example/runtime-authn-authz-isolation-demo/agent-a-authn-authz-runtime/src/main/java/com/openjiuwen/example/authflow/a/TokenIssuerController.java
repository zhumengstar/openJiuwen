/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.a;

import com.openjiuwen.example.authflow.common.DemoTokenService;
import com.openjiuwen.example.authflow.common.DemoUsers;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Stands in for the institutional OAuth token endpoint: exchange a demo username for
 * a signed bearer token carrying that user's tenant and space.
 *
 * @since 2026-10-21
 */
@RestController
public class TokenIssuerController {
    private final DemoTokenService tokens;

    TokenIssuerController(DemoTokenService tokens) {
        this.tokens = tokens;
    }

    /**
     * Issues a user token.
     *
     * @param body JSON with a {@code username} from {@link DemoUsers}
     * @return OAuth-style token response
     */
    @PostMapping("/demo/token")
    public Map<String, Object> issue(@RequestBody Map<String, String> body) {
        String username = body.get("username");
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        try {
            return Map.of("access_token", tokens.issueUserToken(username), "token_type", "Bearer",
                    "expires_in", 3600);
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("Unknown demo user: " + username);
        }
    }
}
