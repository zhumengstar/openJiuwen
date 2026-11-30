/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.customer;

import com.openjiuwen.example.secondary.library.AgentAConfiguration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

/**
 * The customer owns the application's Spring Boot entry point.
 *
 * @since 0.1.2
 */
@SpringBootApplication
@Import(AgentAConfiguration.class)
public class CustomerRuntimeApplication {
    public static void main(String[] args) {
        SpringApplication.run(CustomerRuntimeApplication.class, args);
    }
}
