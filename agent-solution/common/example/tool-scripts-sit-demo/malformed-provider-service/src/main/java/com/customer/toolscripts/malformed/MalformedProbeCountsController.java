/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.malformed;

import com.customer.toolscripts.agent.ProbeCounters;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 测试专用控制面：只暴露探针计数的读取与清零。
 *
 * <p>本宿主与主宿主是两份独立可执行制品，各自在 runtime 服务层持有自己的控制面，
 * 不再经 fixture-core 共享 controller，避免 split package 与跨制品耦合。
 *
 * @since 2026-09-28
 */
@RestController
@RequestMapping("/__sit/tool-scripts")
public final class MalformedProbeCountsController {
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
