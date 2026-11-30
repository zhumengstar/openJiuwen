/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * {@link SmartResearch#runQuietly(String, Runnable)} 清场守卫的直接单测
 * ——守卫本身是行为（SETools G.ERR.08：finally 语义链不得非正常结束）。
 * 异常族边界（G.ERR.02 禁宽 catch）：族内五类吞掉，族外穿透——两半都要锁。
 *
 * <p>mutation：去掉 try-catch → 族内用例红（异常外传）；catch 改回宽
 * RuntimeException → 族外穿透用例红（守卫越权全兜底）。
 */
class RunQuietlyGuardTest {
    @Test
    void normalActionRunsToCompletion() {
        boolean[] ran = {false};
        SmartResearch.runQuietly("test-normal", () -> ran[0] = true);
        assertThat(ran[0]).as("正常 action 必须被执行").isTrue();
    }

    @Test
    void whitelistedRuntimeExceptionsAreSwallowed() {
        // 五个族内类型逐一显式断言（CodeCheck G.ERR.05：不得 throw RuntimeException 型变量）
        String[] familyNames = {"IllegalArgumentException", "IllegalStateException",
                "UnsupportedOperationException", "ClassCastException", "NullPointerException"};
        Runnable[] throwers = {iae(), ise(), uoe(), cce(), npe()};
        for (int i = 0; i < throwers.length; i++) {
            final Runnable thrower = throwers[i];
            assertThatCode(() -> SmartResearch.runQuietly("test-throw", thrower))
                    .as("族内异常 %s 不得外传（G.ERR.08：不得吞掉 research() 的原始异常/返回）",
                            familyNames[i])
                    .doesNotThrowAnyException();
        }
    }

    private static Runnable iae() {
        return () -> {
            throw new IllegalArgumentException("iae");
        };
    }

    private static Runnable ise() {
        return () -> {
            throw new IllegalStateException("ise");
        };
    }

    private static Runnable uoe() {
        return () -> {
            throw new UnsupportedOperationException("uoe");
        };
    }

    private static Runnable cce() {
        return () -> {
            throw new ClassCastException("cce");
        };
    }

    private static Runnable npe() {
        return () -> {
            throw new NullPointerException("npe");
        };
    }

    @Test
    void outOfFamilyRuntimeExceptionPropagatesByDesign() {
        // G.ERR.02 禁宽 catch：守卫只护已知异常族，族外异常按设计穿透（非全兜底）。
        // 锁住边界防回宽：catch RuntimeException 会让本用例红。
        assertThatThrownBy(() -> SmartResearch.runQuietly("test-family-out", () -> {
            throw new ArithmeticException("boom");
        }))
                .as("族外 RuntimeException 按设计穿透")
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void nullActionIsToleratedAsNoOp() {
        assertThatCode(() -> SmartResearch.runQuietly("test-null", null))
                .doesNotThrowAnyException();
    }
}