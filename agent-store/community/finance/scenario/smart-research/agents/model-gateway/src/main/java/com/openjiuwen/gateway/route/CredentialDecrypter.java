/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

/**
 * 模型凭证解密口：model_config.api_key_encrypted（AES）→ 明文。
 * 实现由宿主注入（lead = AesUtil 适配，见 lead config.ModelGatewayConfig），
 * gateway 不持有密钥材料。
 *
 * @since v1.0.0
 */
@FunctionalInterface
public interface CredentialDecrypter {
    /**
     * 解密。
     *
     * @param encrypted 已加密。
     * @return 返回解密的结果。
     */
    String decrypt(String encrypted);
}
