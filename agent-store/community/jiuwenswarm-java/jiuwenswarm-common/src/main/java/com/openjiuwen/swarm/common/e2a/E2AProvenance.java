/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Records the provenance of an E2A envelope.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.models.E2AProvenance} dataclass. Mutable POJO.
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class E2AProvenance {
    private String sourceProtocol = E2AConstants.E2A_SOURCE_PROTOCOL_E2A;
    private String converter;
    private String convertedAt;
    private Map<String, Object> details = new LinkedHashMap<>();

    public E2AProvenance() {
    }

    public E2AProvenance(String sourceProtocol) {
        this.sourceProtocol = sourceProtocol != null ? sourceProtocol : E2AConstants.E2A_SOURCE_PROTOCOL_E2A;
    }

    public String getSourceProtocol() {
        return sourceProtocol;
    }

    public void setSourceProtocol(String sourceProtocol) {
        this.sourceProtocol = sourceProtocol;
    }

    public String getConverter() {
        return converter;
    }

    public void setConverter(String converter) {
        this.converter = converter;
    }

    public String getConvertedAt() {
        return convertedAt;
    }

    public void setConvertedAt(String convertedAt) {
        this.convertedAt = convertedAt;
    }

    public Map<String, Object> getDetails() {
        return details;
    }

    public void setDetails(Map<String, Object> details) {
        this.details = details != null ? details : new LinkedHashMap<>();
    }
}
