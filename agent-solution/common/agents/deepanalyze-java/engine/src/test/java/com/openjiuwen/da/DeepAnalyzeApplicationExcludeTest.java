/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

/**
 * 启动类数据源自动配置排除的守卫测试：测试 classpath 含 H2 会遮蔽
 * DataSourceAutoConfiguration 在无 spring.datasource.url 时的 fail-fast，
 * 运行态无法在本模块复现，故以防回归断言守住 exclude 声明不被移除；
 * 行为级回归由无占位数据源的 DaHostStartupE2EIT 承接。
 *
 * @since 0.1.1
 */
class DeepAnalyzeApplicationExcludeTest {
    @Test
    void applicationExcludesDataSourceAutoConfiguration() {
        SpringBootApplication annotation =
                DeepAnalyzeApplication.class.getAnnotation(SpringBootApplication.class);
        assertThat(annotation.exclude()).contains(DataSourceAutoConfiguration.class);
    }
}
