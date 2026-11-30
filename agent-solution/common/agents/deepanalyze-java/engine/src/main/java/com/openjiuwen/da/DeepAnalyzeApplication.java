/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da;

import com.openjiuwen.da.config.DaRunTimeout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

/**
 * DeepAnalyze 宿主 Agent Spring Boot 启动入口。
 *
 * <p>扫描包路径（对齐 EDP 先例）：</p>
 * <ul>
 *     <li>{@code com.openjiuwen.service.app.autoconfigure} - agent-runtime A2A/Query 端点</li>
 *     <li>{@code com.openjiuwen.service.adapters.agentcore.autoconfigure} - agentcore 中间件适配</li>
 *     <li>{@code com.openjiuwen.service.adapters.agentcore.ext.autoconfigure} -
 *         ext 自动装配（并发、OTel、SkillHub、远程 A2A 工具安装）</li>
 *     <li>{@code com.openjiuwen.da} - DeepAnalyze 宿主自身 Bean</li>
 * </ul>
 *
 * <p>排除 Boot 的 DataSource 自动配置（issue #358）：共享 PG 数据面为默认关闭的
 * opt-in 能力，其数据源由 DaCompatAutoConfiguration 自建 Hikari（只读、超时自控），
 * 不经 Boot 装配；starter-jdbc 在场会激活 DataSourceAutoConfiguration 并在
 * 缺 spring.datasource.url 时 fail-fast，与"默认配置可独立启动"（验收出口 #1）冲突。</p>
 *
 * @since 0.1.1
 */
@SpringBootApplication(scanBasePackages = {"com.openjiuwen.service.app.autoconfigure",
        "com.openjiuwen.service.adapters.agentcore.autoconfigure",
        "com.openjiuwen.service.adapters.agentcore.ext.autoconfigure", "com.openjiuwen.da"},
        exclude = DataSourceAutoConfiguration.class)
public class DeepAnalyzeApplication {
    private static final Logger LOGGER = LoggerFactory.getLogger(DeepAnalyzeApplication.class);

    /**
     * 应用启动入口。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        LOGGER.info("DeepAnalyze Agent Application starting...");
        SpringApplication application = new SpringApplication(DeepAnalyzeApplication.class);
        // 单轮运行时长上限要在 core 类加载前写进 core 的系统属性，故在环境就绪事件里做
        application.addListeners(new DaRunTimeout());
        application.run(args);
    }
}
