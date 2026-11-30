/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.LayoutBase;

/**
 * Logback Layout 包装器，在原始 Layout 输出后应用脱敏策略。
 *
 * <p>工作原理：
 * <ol>
 *   <li>委托原始 Layout 完成日志行格式化</li>
 *   <li>对格式化后的完整日志行调用 {@link LogDesensitizeStrategy#desensitize}</li>
 *   <li>返回脱敏后的日志行</li>
 * </ol>
 *
 * @since 2026-09-18
 */
public class DesensitizingLayout extends LayoutBase<ILoggingEvent> {
    private final Layout<ILoggingEvent> delegate;
    private final LogDesensitizeStrategy strategy;

    public DesensitizingLayout(Layout<ILoggingEvent> delegate, LogDesensitizeStrategy strategy) {
        this.delegate = delegate;
        this.strategy = strategy;
    }

    @Override
    public String doLayout(ILoggingEvent event) {
        String formatted = delegate.doLayout(event);
        if (formatted == null || formatted.isEmpty()) {
            return formatted;
        }
        return strategy.desensitize(formatted);
    }

    @Override
    public void start() {
        if (delegate != null) {
            delegate.start();
        }
        super.start();
    }

    @Override
    public void stop() {
        if (delegate != null) {
            delegate.stop();
        }
        super.stop();
    }
}
