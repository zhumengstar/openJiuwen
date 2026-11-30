/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finance.l1agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * L1 MOA Agent 入口：负责意图识别与分发，理财购买诉求委派给 L2 MOA Agent。
 *
 * @since 0.1.0
 */
@SpringBootApplication
public class L1MoaAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(L1MoaAgentApplication.class, args);
    }
}
