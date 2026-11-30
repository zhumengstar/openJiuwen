/* Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved. */
package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Snapshot-bound newest-first cursor pages for the external 0.2.7 client. */
record HistoryCursorPage(List<HistoryRecord> records, Map<String, Object> metadata) {
    static HistoryCursorPage select(String sessionId, List<HistoryRecord> all, Object cursor, int requestedLimit) {
        int end = all.size();
        int offset = end;
        String anchor = end == 0 ? "" : String.valueOf(all.get(end - 1).toMap().get("id"));
        if (cursor != null) {
            String encoded = String.valueOf(cursor);
            if (encoded.length() > 4096) throw new IllegalArgumentException("Invalid history cursor");
            Map<String, Object> decoded;
            try {
                decoded = Json.parseMap(new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8));
                if (!sessionId.equals(decoded.get("session_id"))) throw new IllegalArgumentException("Wrong session");
                end = ((Number) decoded.get("end")).intValue();
                offset = ((Number) decoded.get("offset")).intValue();
                anchor = String.valueOf(decoded.get("anchor"));
            } catch (RuntimeException error) { throw new IllegalArgumentException("Invalid history cursor"); }
            if (end < 0 || end > all.size() || offset < 0 || offset > end
                    || (end > 0 && !anchor.equals(String.valueOf(all.get(end - 1).toMap().get("id"))))) {
                throw new IllegalArgumentException("History snapshot expired; reload the session");
            }
        }
        int limit = Math.max(1, Math.min(200, requestedLimit));
        int start = Math.max(0, offset - limit);
        List<HistoryRecord> records = new ArrayList<>(all.subList(start, offset));
        Collections.reverse(records);
        String next = start == 0 ? null : Base64.getUrlEncoder().withoutPadding().encodeToString(Json.stringify(
                Map.of("session_id", sessionId, "end", end, "offset", start, "anchor", anchor))
                .getBytes(StandardCharsets.UTF_8));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("cursor", cursor);
        metadata.put("next_cursor", next);
        metadata.put("has_more", next != null);
        metadata.put("snapshot_id", anchor);
        metadata.put("snapshot_end", end);
        return new HistoryCursorPage(List.copyOf(records), metadata);
    }
}
