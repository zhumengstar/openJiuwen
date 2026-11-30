/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.harness.tools.CronToolBackend;

import java.util.List;
import java.util.Map;

/**
 * JiuwenSwarm cron backend extension for the three Python 0.2.5 operations that
 * are not present in the current agent-core Java {@link CronToolBackend} SPI.
 */
public interface SwarmCronToolBackend extends CronToolBackend {
    Map<String, Object> getJob(String jobId) throws Exception;

    Map<String, Object> toggleJob(String jobId, boolean enabled) throws Exception;

    List<Map<String, Object>> previewJob(String jobId, int count) throws Exception;
}
