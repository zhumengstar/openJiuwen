/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.mock.env.MockEnvironment;

/**
 * 媒体库装配条件：deepanalyze.data.media-dir 配了非空值才装配（application.yml 里该键恒在，没设 DA_DATA_DIR 时是空串）。
 *
 * @since 0.1.3
 */
class DaMediaDirConditionTest {
    private final DaCompatAutoConfiguration.MediaDirConfigured condition =
            new DaCompatAutoConfiguration.MediaDirConfigured();

    @Test
    void mediaDir_blankOrAbsent_notWired_otherwiseWired() {
        assertThat(matches(null)).isFalse();
        assertThat(matches("")).isFalse();
        assertThat(matches("  ")).isFalse();
        assertThat(matches("/app/data")).isTrue();
    }

    private boolean matches(String mediaDir) {
        MockEnvironment environment = new MockEnvironment();
        if (mediaDir != null) {
            environment.setProperty("deepanalyze.data.media-dir", mediaDir);
        }
        ConditionContext context = mock(ConditionContext.class);
        when(context.getEnvironment()).thenReturn(environment);
        return condition.matches(context, mock(AnnotatedTypeMetadata.class));
    }
}
