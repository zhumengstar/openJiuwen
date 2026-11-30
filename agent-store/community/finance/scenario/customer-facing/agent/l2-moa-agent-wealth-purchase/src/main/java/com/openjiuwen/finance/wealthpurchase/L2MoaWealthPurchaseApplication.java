/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finance.wealthpurchase;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * L2 MOA Agent 理财购买场景启动类。
 *
 * <p>MOA 的自动装配全部由 moa-agent 依赖中的
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} 引入，
 * 本工程只做业务配置覆盖，不扫描、不修改基座代码。</p>
 *
 * @since 0.1.0
 */
@SpringBootApplication
public class L2MoaWealthPurchaseApplication {
    public static void main(String[] args) {
        SpringApplication.run(L2MoaWealthPurchaseApplication.class, args);
    }
}
