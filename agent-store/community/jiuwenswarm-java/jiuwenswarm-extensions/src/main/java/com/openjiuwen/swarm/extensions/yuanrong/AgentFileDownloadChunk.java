/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.yuanrong;

/** A ranged file download result from a YuanRong agent instance. */
public record AgentFileDownloadChunk(byte[] data, String path, long offset, int chunkSize, long size,
        String contentType, boolean eof) {
    public AgentFileDownloadChunk {
        data = data == null ? new byte[0] : data.clone();
    }

    @Override
    public byte[] data() {
        return data.clone();
    }
}
