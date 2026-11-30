/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.multipart;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * FEAT-036 R-EDPAgent-1 multipart 样例入口。
 *
 * <p>与 edp-agent-integration-demo（ABCDE 网关协议适配）不同，本工程不自带
 * 协议适配器，而是直接复用引擎内置样例适配器
 * {@code com.openjiuwen.edp.config.EdpaCustomRestAdapter}：
 *
 * <ul>
 *   <li>表单字段 {@code message} → {@code Part(text)}</li>
 *   <li>multipart 上传文件 → {@code Part(raw)}（宿主侧 base64 编码，框架仅保留 raw bytes）</li>
 *   <li>其余表单/JSON 字段 → {@code Part(data)}</li>
 * </ul>
 *
 * <p>该适配器经 {@code scanBasePackages = "com.openjiuwen.edp"} 注册为
 * {@code CustomRestProtocolAdapter} Bean；配置
 * {@code openjiuwen.service.custom-rest.query-path} 后 Custom REST 入口激活。
 * 容器层 multipart 上限见 application.yml（设计文档 FEAT-036 §6.2）。
 *
 * @since 2026-08-28
 */

@SpringBootApplication(scanBasePackages = {
    "com.customer.multipart",
    "com.openjiuwen.edp"
})
public class MultipartSampleApplication {
    public static void main(String[] args) {
        SpringApplication.run(MultipartSampleApplication.class, args);
    }
}
