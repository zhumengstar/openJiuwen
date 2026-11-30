/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * lead-agent — 编排调度中心启动类。
 * 
 * <p>框架方案 §3 总体架构的 Orchestrator：统一网关 + 调度管线（意图识别 → 路由 → 兜底）
 * + Agent Registry + Health Monitor + 思维链/溯源横切。
 * 
 * <p>lead-agent 本身也是一个 Agent（注册在 lead-agent/，遵循相同约定），
 * 但它不通过 A2A 暴露，而是作为 HTTP 服务接收前端请求，再通过 A2A 客户端调用子 Agent。
 * 
 * <p>{@code @EnableScheduling} 启用 HealthMonitor 的 @Scheduled 心跳扫描与主动探测。
 * 
 * <p>M1（model-gateway 搬家）：gateway 的 @Service（RouteService 等）/持久化实体与仓库
 * （model_config/model_route_config/token_usage）迁入 com.openjiuwen.gateway 包——扫描 basePackages 扩入 gateway。
 * 
 * <p><b>行内降级适配</b>：已摘除 {@code @EntityScan} / {@code @EnableJpaRepositories} 与
 * {@code spring-boot-starter-data-jpa}。持久化改由 {@code com.openjiuwen.gateway.persistence.JdbcDao}
 * 基类 + 各 {@code XxxRepositoryImpl}（JdbcTemplate 手写 SQL）承担，仓库接口签名不变，
 * 注入点零改动。建表改由 {@code schema.sql}（{@code spring.sql.init}）承担，见 application.yml。
 *
 * @since v1.0.0
 */
@SpringBootApplication
@ComponentScan(basePackages = {"com.openjiuwen.lead", "com.openjiuwen.gateway"})
@EnableScheduling
public class LeadAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(LeadAgentApplication.class, args);
    }
}
