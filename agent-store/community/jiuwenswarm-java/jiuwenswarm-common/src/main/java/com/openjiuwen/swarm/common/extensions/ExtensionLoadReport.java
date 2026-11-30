/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable, deterministic extension loading report. */
public final class ExtensionLoadReport {
    private static final ExtensionLoadReport EMPTY = new ExtensionLoadReport(List.of());

    private final List<ExtensionLoadResult> results;

    public ExtensionLoadReport(List<ExtensionLoadResult> results) {
        this.results = Collections.unmodifiableList(new ArrayList<>(results == null ? List.of() : results));
    }

    public static ExtensionLoadReport empty() {
        return EMPTY;
    }

    public List<ExtensionLoadResult> results() {
        return results;
    }

    public List<ExtensionLoadResult> byStatus(ExtensionLoadStatus status) {
        return results.stream().filter(item -> item.status() == status).toList();
    }

    public boolean hasFailures() {
        return results.stream().anyMatch(item -> item.status() == ExtensionLoadStatus.FAILED);
    }
}
