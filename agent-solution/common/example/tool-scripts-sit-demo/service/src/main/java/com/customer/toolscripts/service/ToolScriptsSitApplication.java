/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Boot entry point of the FEAT-038/039 tool-scripts SIT host.
 *
 * @since 2026-09-28
 */
@SpringBootApplication(scanBasePackages = {"com.openjiuwen.edp", "com.customer.toolscripts"})
public class ToolScriptsSitApplication {
    public static void main(String[] args) {
        SpringApplication.run(ToolScriptsSitApplication.class, args);
    }
}
