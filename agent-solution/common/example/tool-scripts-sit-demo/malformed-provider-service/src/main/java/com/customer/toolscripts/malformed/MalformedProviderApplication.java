/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.malformed;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Boot entry point of the malformed-provider SIT host (FEAT-038/039 negative-path fixture).
 *
 * @since 2026-09-28
 */
@SpringBootApplication(scanBasePackages = {"com.openjiuwen.edp", "com.customer.toolscripts"})
public class MalformedProviderApplication {
    public static void main(String[] args) {
        SpringApplication.run(MalformedProviderApplication.class, args);
    }
}
