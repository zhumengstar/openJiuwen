/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import java.util.List;

/** A newest-first page of persisted history records. */
public record HistoryPage(String sessionId, int pageIndex, int totalPages, List<HistoryRecord> records) {
    public HistoryPage {
        records = List.copyOf(records);
    }
}
