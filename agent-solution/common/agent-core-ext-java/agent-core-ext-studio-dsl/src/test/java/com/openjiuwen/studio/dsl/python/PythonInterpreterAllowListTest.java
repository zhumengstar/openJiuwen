/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * Allow-list checks for Python interpreter argv[0].
 *
 * @since 2026-08-28
 */
class PythonInterpreterAllowListTest {
    @Test
    void allowsDefaultPythonBinaries() {
        assertThat(PythonExecRequest.normalizeInterpreter(null)).isEqualTo("python3");
        assertThat(PythonExecRequest.normalizeInterpreter("python")).isEqualTo("python");
        assertThat(PythonExecRequest.normalizeInterpreter("python3.12")).isEqualTo("python3.12");
    }

    @Test
    void rejectsPathsAndArbitraryBinaries() {
        assertThatThrownBy(() -> PythonExecRequest.normalizeInterpreter("/usr/bin/python3"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PythonExecRequest.normalizeInterpreter("bash"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PythonExecRequest.normalizeInterpreter("python3;id"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
