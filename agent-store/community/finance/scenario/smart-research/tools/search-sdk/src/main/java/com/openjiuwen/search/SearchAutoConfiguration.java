/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.ComponentScan;

/**
 * 搜索 SDK 自动配置。
 * 
 * <p>消费方引 search-sdk 依赖即生效，{@link BochaSearchClient}/{@link PetalSearchClient}
 * 均装配（多源并存），由 {@link SearchRouter} 按「key 已配」收集成路由表、按 {@code search.provider}
 * 定默认源。消费方无需改 {@code @ComponentScan}——Spring Boot 经 {@code AutoConfiguration.imports}
 * 自动注册本配置，区别于 framework-sdk 靠消费方 scanBasePackages 显式扫描。
 * 
 * <p>{@code @ComponentScan} 扫 {@code com.openjiuwen.search} 下的 {@code @Component}。
 *
 * @since v1.0.0
 */
@AutoConfiguration
@ComponentScan(basePackages = "com.openjiuwen.search")
public class SearchAutoConfiguration {
}
