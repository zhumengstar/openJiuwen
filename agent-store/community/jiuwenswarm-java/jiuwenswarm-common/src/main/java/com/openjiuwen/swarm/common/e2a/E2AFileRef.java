/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * File reference (for {@code params.files} / {@code params.attachments}, aligning with MCP/A2A shapes).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.models.E2AFileRef} dataclass. The Python {@code _meta} private
 * field serializes to the JSON key {@code "_meta"} (kept public as {@code meta} with a {@code _meta} JSON binding).
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class E2AFileRef {
    private String uri;
    private String name;
    private String mimeType;

    @JsonProperty("size")
    private Integer size;

    @JsonProperty("_meta")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> meta = new LinkedHashMap<>();

    public E2AFileRef() {
    }

    public E2AFileRef(String uri) {
        this.uri = uri;
    }

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getMimeType() {
        return mimeType;
    }

    public void setMimeType(String mimeType) {
        this.mimeType = mimeType;
    }

    public Integer getSize() {
        return size;
    }

    public void setSize(Integer size) {
        this.size = size;
    }

    public Map<String, Object> getMeta() {
        return meta;
    }

    public void setMeta(Map<String, Object> meta) {
        this.meta = meta != null ? meta : new LinkedHashMap<>();
    }
}
