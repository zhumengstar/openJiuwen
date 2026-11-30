package com.openjiuwen.swarm.gateway.channel_manager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ChannelManagerLifecycleTest {
    @Test
    void startsInRegistrationOrderAndStopsOnceInReverseOrder() {
        List<String> events = new ArrayList<>();
        ChannelManager manager = new ChannelManager(null, Map.of());
        TestChannel first = new TestChannel("first", events);
        TestChannel shared = new TestChannel("shared", events);
        manager.registerChannel(first);
        manager.registerChannel("tui", shared);
        manager.registerChannel("acp", shared);

        manager.startChannels().join();
        manager.stopChannels().join();

        assertThat(events).containsExactly("start:first", "start:shared", "stop:shared", "stop:first");
    }

    @Test
    void validatesRegistrationAndDelegatesInboundRegistration() {
        ChannelManager manager = new ChannelManager(null, Map.of());
        TestChannel first = new TestChannel("first", new ArrayList<>());
        assertThatThrownBy(() -> manager.registerChannel("", first)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> manager.registerChannel("first", null)).isInstanceOf(IllegalArgumentException.class);
        manager.registerChannelWithInbound(first, ignored -> { });
        assertThatThrownBy(() -> manager.registerChannel("first", new TestChannel("other", new ArrayList<>())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(manager.getChannel("first")).isSameAs(first);
    }

    private static final class TestChannel extends BaseChannel {
        private final List<String> events;
        TestChannel(String id, List<String> events) { super(Map.of(), new RobotMessageRouter()); name = id; this.events = events; }
        @Override public CompletableFuture<Void> start() { running = true; events.add("start:" + name); return CompletableFuture.completedFuture(null); }
        @Override public CompletableFuture<Void> stop() { running = false; events.add("stop:" + name); return CompletableFuture.completedFuture(null); }
    }

}
