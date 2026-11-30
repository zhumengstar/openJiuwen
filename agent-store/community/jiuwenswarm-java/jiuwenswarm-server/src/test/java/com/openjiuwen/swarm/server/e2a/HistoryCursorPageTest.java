package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.swarm.common.session.HistoryRecord;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HistoryCursorPageTest {
    @Test
    void snapshotCursorExcludesLaterAppendsAndRejectsOtherSessionsAndRewinds() {
        List<HistoryRecord> records = new ArrayList<>();
        for (int index = 0; index < 6; index++) records.add(HistoryRecord.user("r" + index, "web", "" + index, index));
        HistoryCursorPage first = HistoryCursorPage.select("s1", records, null, 2);
        assertThat(first.records()).extracting(HistoryRecord::content).containsExactly("5", "4");
        assertThat(first.metadata()).containsEntry("cursor", null).containsEntry("has_more", true)
                .containsEntry("snapshot_end", 6);
        Object cursor = first.metadata().get("next_cursor");
        records.add(HistoryRecord.user("new", "web", "new", 9));
        HistoryCursorPage second = HistoryCursorPage.select("s1", records, cursor, 10);
        assertThat(second.records()).extracting(HistoryRecord::content).containsExactly("3", "2", "1", "0");
        assertThat(second.metadata()).containsEntry("has_more", false).containsEntry("next_cursor", null);
        assertThatThrownBy(() -> HistoryCursorPage.select("other", records, cursor, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HistoryCursorPage.select("s1", records.subList(0, 2), cursor, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
