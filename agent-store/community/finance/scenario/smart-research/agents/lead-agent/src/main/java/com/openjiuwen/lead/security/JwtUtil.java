/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * JWT 签发/校验工具 — HMAC-SHA256 无状态 token。
 * 
 * <p>claims：sub=userId、username、roleId、iat、exp。签发用 {@link #generateToken}，
 * 校验用 {@link #parse}（过期/签名错/格式错抛 JwtException，由 filter 捕获转 401）。
 * 
 * <p>密钥走 jwt.secret 环境变量（≥32 字节），默认值仅演示。
 *
 * @since v1.0.0
 */
@Component
public class JwtUtil {
    private static final Logger log = LoggerFactory.getLogger(JwtUtil.class);

    @Value("${jwt.secret:}")
    private String secret;

    @Value("${jwt.expiration-hours:8}")
    private long expirationHours;

    private SecretKey key;

    @PostConstruct
    void init() {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            // 不足 32 字节补齐（HMAC-SHA256 要求 ≥32），避免启动失败；生产应配足够长密钥
            byte[] padded = new byte[32];
            System.arraycopy(bytes, 0, padded, 0, bytes.length);
            bytes = padded;
            log.warn("JWT secret insufficient 32 bytes, auto-padded (configure a long enough secret in production)");
        }
        this.key = Keys.hmacShaKeyFor(bytes);
    }

    /**
     * 签发 token：claims 含 userId/username/roleId，过期时间 expirationHours 小时。 
     *
     * @param userId 用户ID。
     * @param username 用户名。
     * @param roleId 岗位ID。
     * @return 返回生成令牌的结果。
     */
    public String generateToken(String userId, String username, String roleId) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(userId)
                .claim("username", username)
                .claim("roleId", roleId)
                .issuedAt(new java.util.Date(now))
                .expiration(new java.util.Date(now + Duration.ofHours(expirationHours).toMillis()))
                .signWith(key)
                .compact();
    }

    /**
     * 解析 token，返回 claims（sub=userId/username/roleId）。
     * 失败抛 JwtException（过期/签名错/格式错），调用方应捕获转 401。
     *
     * @param token 令牌。
     * @return 返回解析的结果。
     * @throws JwtException 处理失败时抛出。
     */
    public Claims parse(String token) throws JwtException {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /**
     * 从 claims 构造 UserPrincipal。 
     *
     * @param c 参数 c。
     * @return 返回处理结果。
     */
    public static UserPrincipal toPrincipal(Claims c) {
        String userId = c.getSubject();
        String username = c.get("username", String.class);
        String roleId = c.get("roleId", String.class);
        return new UserPrincipal(userId, username, roleId);
    }
}
