/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.todos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.harness.tools.TodoStorage;
import com.openjiuwen.harness.tools.TodoStorageProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * DaOwnPgTodoStorageProvider 单测（L2 §7.4）：SPI 发现、create 经静态桥、
 * 桥未注入时明确异常、TTL 配置面消费。
 *
 * @since 0.1.4
 */
public class DaOwnPgTodoStorageProviderTest {
    /**
     * 桥状态隔离（reset 为包内测试面——生产禁用）。
     */
    @AfterEach
    void resetBridge() {
        DaOwnDataSourceBridge.reset();
    }

    /**
     * SPI：ServiceLoader 发现本 provider、typeName=da_own_pg、
     * META-INF/services 登记文件内容一致。
     *
     * @throws Exception SPI 资源读取失败
     */
    @Test
    void spiDiscovery_andTypeName() throws Exception {
        assertThat(new DaOwnPgTodoStorageProvider().typeName())
                .isEqualTo(DaOwnPgTodoStorageProvider.TYPE_NAME);
        boolean found = false;
        for (TodoStorageProvider provider : ServiceLoader.load(TodoStorageProvider.class)) {
            found = found || DaOwnPgTodoStorageProvider.TYPE_NAME.equals(provider.typeName());
        }
        assertThat(found).as("ServiceLoader should discover da_own_pg").isTrue();
        try (InputStream services = getClass().getResourceAsStream(
                "/META-INF/services/com.openjiuwen.harness.tools.TodoStorageProvider")) {
            assertThat(services).isNotNull();
            assertThat(new String(services.readAllBytes(), StandardCharsets.UTF_8))
                    .contains(DaOwnPgTodoStorageProvider.class.getName());
        }
    }

    /**
     * create 经静态桥：桥注入后创建成功（TTL 缺省与在场两形态）。
     */
    @Test
    void create_viaBridge_withAndWithoutTtl() {
        DaOwnDataSourceBridge.inject(new org.springframework.jdbc.datasource
                .DriverManagerDataSource());
        TodoStorage plain = new DaOwnPgTodoStorageProvider().create(Map.of());
        TodoStorage withTtl = new DaOwnPgTodoStorageProvider().create(Map.of("ttlSeconds", 5));
        TodoStorage withIso = new DaOwnPgTodoStorageProvider().create(Map.of("ttl", "PT10S"));
        assertThat(plain).isNotNull();
        assertThat(withTtl).isNotNull();
        assertThat(withIso).isNotNull();
    }

    /**
     * 桥未注入：create 明确异常（数据面未启用而配 da_own_pg 的形态——
     * 装配面应避免，Provider 侧不静默）。
     */
    @Test
    void create_withoutBridge_throwsExplicit() {
        DaOwnDataSourceBridge.reset();
        DaOwnPgTodoStorageProvider provider = new DaOwnPgTodoStorageProvider();
        assertThatThrownBy(() -> provider.create(Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not injected");
    }
}
