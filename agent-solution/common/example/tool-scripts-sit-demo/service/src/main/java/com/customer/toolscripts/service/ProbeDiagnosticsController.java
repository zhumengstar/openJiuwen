/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.service;

import com.customer.toolscripts.agent.ProbeCounters;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 测试专用控制面：只读取/清零探针计数，不参与 Agent 执行语义。
 *
 * <p>SIT fixture 的控制面归 runtime 服务层；语义层（fixture-core）保持纯 Java。
 *
 * @since 2026-09-28
 */
@RestController
@RequestMapping("/__sit/tool-scripts")
public final class ProbeDiagnosticsController {
    /**
     * Returns the current probe counter snapshot.
     *
     * @return counter values keyed by probe key
     */
    @GetMapping("/counts")
    public Map<String, Integer> counts() {
        return ProbeCounters.snapshot();
    }

    /**
     * Clears all probe counters.
     */
    @DeleteMapping("/counts")
    public void clear() {
        ProbeCounters.clear();
    }
}
