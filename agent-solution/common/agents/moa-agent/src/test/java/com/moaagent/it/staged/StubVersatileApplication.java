/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Primary;

/**
 * 进程内 stub versatile runtime（真 a2a serving，handler 走脚本）。
 * 三域共用一个 stub 进程：SUT 侧 registry 以三个名字各注册一张指向本 stub 的卡。
 *
 * 扫描隔离（关键，spike-05 StubL2Application 注释同款）：本类绝不能带 @Configuration 系
 * stereotype——Spike11Application 扫 com.coeagent.staged 全包，测试类路径上的本类若可被
 * 扫到会把 null stubHandler 注入 SUT 上下文摧毁装配。作为
 * SpringApplicationBuilder 显式源，lite 模式下照常生效。
 *
 * @since 0.1.0
 */
final class StubVersatileApplication {
    private static volatile StubVersatileHandler pendingHandler;

    static ConfigurableApplicationContext start(StubVersatileHandler handler) {
        pendingHandler = handler;
        return new SpringApplicationBuilder(StubVersatileRuntime.class)
                .run("--server.port=0", "--spring.application.name=stub-versatile",
                        "--openjiuwen.service.a2a.push-notifications=true",
                        ("--spring.autoconfigure.exclude=com.openjiuwen.service.app.custom.rest.Cu"
                                + "stomRestAutoConfiguration,"
                                + "com.moaagent.runtime.orchestration.IntentCandidateConfiguration,"
                                + "com.moaagent.runtime.script.ScriptEnvironmentConfiguration,"
                                + "com.moaagent.runtime.skill.NativeSkillConfiguration,"
                                + "com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration,"
                                + "com.moaagent.runtime.customrest.MoaCustomRestConfiguration"));
    }

    @EnableAutoConfiguration
    @ComponentScan(basePackages = {"com.openjiuwen.service.app.controller",
            "com.openjiuwen.service.app.lifecycle"})
    static class StubVersatileRuntime {
        @Bean
        @Primary
        AgentHandler stubHandler() {
            return pendingHandler;
        }
    }
}
