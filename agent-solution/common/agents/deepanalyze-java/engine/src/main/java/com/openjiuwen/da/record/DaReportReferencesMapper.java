/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.tools.env.PushReference;

import java.util.ArrayList;
import java.util.List;

/**
 * 推送引用条目→报告引用行的映射（FEAT-069 §3.4）——消毒＋序号固化＋
 * level 缺省 L1（词表 L0/L1/L2）。
 *
 * @since 0.1.4
 */
public final class DaReportReferencesMapper {
    private DaReportReferencesMapper() {
    }

    /**
     * 映射引用条目列表。
     *
     * @param references 推送引用条目（可空）
     * @return 报告引用行（空输入为空列表）
     */
    public static List<DaReportRepo.ReportReferenceRecord> map(final List<PushReference> references) {
        List<DaReportRepo.ReportReferenceRecord> rows = new ArrayList<>();
        if (references == null) {
            return rows;
        }
        int index = 0;
        for (PushReference ref : references) {
            if (ref == null) {
                continue;
            }
            rows.add(new DaReportRepo.ReportReferenceRecord(index++,
                    defaultText(DaChunkEventMapper.sanitize(ref.docId()).orElse(null)),
                    defaultText(DaChunkEventMapper.sanitize(ref.pageId()).orElse(null)),
                    defaultText(DaChunkEventMapper.sanitize(ref.title()).orElse(null)),
                    normalizeLevel(ref.level()),
                    defaultText(DaChunkEventMapper.sanitize(ref.snippet()).orElse(null)),
                    defaultText(DaChunkEventMapper.sanitize(ref.highlight()).orElse(null))));
        }
        return rows;
    }

    private static String defaultText(final String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static String normalizeLevel(final String level) {
        String safe = level == null ? "" : level.strip();
        return "L0".equals(safe) || "L1".equals(safe) || "L2".equals(safe) ? safe : "L1";
    }
}
