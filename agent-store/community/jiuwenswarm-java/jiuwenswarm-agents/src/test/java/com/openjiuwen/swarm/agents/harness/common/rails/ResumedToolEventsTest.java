package com.openjiuwen.swarm.agents.harness.common.rails;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResumedToolEventsTest {
    @Test
    void isolatesSessionsAndOnlyUnbindsTheOwningRequest() {
        Object owner = new Object();
        var events = new ArrayList<Map<String, Object>>();
        ResumedToolEvents.bind("resume-fixture", owner, events::add);
        try {
            assertThatThrownBy(() -> ResumedToolEvents.bind("resume-fixture", new Object(), events::add))
                    .isInstanceOf(IllegalStateException.class);
            ResumedToolEvents.publish("other-session", "tool_result", Map.of());
            ResumedToolEvents.unbind("resume-fixture", new Object());
            ResumedToolEvents.publish("resume-fixture", "tool_result", Map.of("success", true));
            assertThat(events).singleElement().satisfies(event -> assertThat(event).containsEntry("type", "tool_result"));
        } finally {
            ResumedToolEvents.unbind("resume-fixture", owner);
        }
        ResumedToolEvents.publish("resume-fixture", "tool_result", Map.of());
        assertThat(events).hasSize(1);
    }
}
