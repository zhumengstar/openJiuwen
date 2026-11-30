/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import java.util.Map;

/** Runtime boundary for dedicated vision and audio model clients. */
public interface SwarmMultimodalBackend {
    Object imageOcr(String pathOrUrl, String prompt) throws Exception;

    Object answerImage(String pathOrUrl, String question) throws Exception;

    Object transcribeAudio(String pathOrUrl) throws Exception;

    Object answerAudio(String pathOrUrl, String question) throws Exception;

    Object audioMetadata(String pathOrUrl) throws Exception;

    default Map<String, Object> capabilities() {
        return Map.of("vision", true, "audio", true);
    }
}
