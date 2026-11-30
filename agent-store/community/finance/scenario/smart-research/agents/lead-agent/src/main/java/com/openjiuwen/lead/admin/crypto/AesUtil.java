/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.crypto;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

/**
 * AES 加解密工具 — 模型 apiKey 入库加密 / 出库解密。
 * 
 * <p>密钥从配置 {@code crypto.aes-key} 读（走环境变量，不入仓库）。
 * 算法 AES/ECB/PKCS5Padding（简单够用；生产可换 GCM）。
 * 密钥不足 16 字节时右补 0 到 16 字节。
 *
 * @since v1.0.0
 */
@Component
public class AesUtil {
    private static final Logger log = LoggerFactory.getLogger(AesUtil.class);
    private static final String ALGO = "AES";

    private final SecretKeySpec keySpec;

    public AesUtil(@Value("${crypto.aes-key:}") String key) {
        byte[] keyBytes = fixKey(key.getBytes(StandardCharsets.UTF_8));
        this.keySpec = new SecretKeySpec(keyBytes, ALGO);
    }

    /**
     * 加密 → Base64 字符串。空值原样返回。 
     *
     * @param plain 纯文本。
     * @return 返回加密的结果。
     */
    public String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) {
            return plain;
        }
        try {
            Cipher cipher = Cipher.getInstance(ALGO);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec);
            return Base64.getEncoder().encodeToString(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            log.warn("AES encrypt failed, return plain: {}", e.getMessage());
            return plain;
        }
    }

    /**
     * 解密 Base64 字符串 → 明文。空值或非密文原样返回。 
     *
     * @param cipherText 密文文本。
     * @return 返回解密的结果。
     */
    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isEmpty()) {
            return cipherText;
        }
        try {
            Cipher cipher = Cipher.getInstance(ALGO);
            cipher.init(Cipher.DECRYPT_MODE, keySpec);
            return new String(cipher.doFinal(Base64.getDecoder().decode(cipherText)), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // 边界兜底：密文非法/非 Base64（IllegalArgumentException）或解密失败（GeneralSecurityException），
            // 可能是明文（旧数据未加密），原样返回
            return cipherText;
        }
    }

    /**
     * 脱敏展示：abcdefgh12345678 → abc****5678（保留前3后4）。 
     *
     * @param plain 纯文本。
     * @return 返回脱敏的结果。
     */
    public static String mask(String plain) {
        if (plain == null || plain.length() <= 8) {
            return "****";
        }
        return plain.substring(0, 3) + "****" + plain.substring(plain.length() - 4);
    }

    private static byte[] fixKey(byte[] raw) {
        byte[] fixed = new byte[16];
        int len = Math.min(raw.length, 16);
        System.arraycopy(raw, 0, fixed, 0, len);
        return fixed;
    }
}
