/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime.transport.broker.rocketmq;

import com.openjiuwen.bus.forwarding.runtime.transport.BrokerTopicResolver;
import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.broker.BrokerForwardingConsumerPort;
import com.openjiuwen.bus.forwarding.spi.broker.BrokerInboundMessage;
import com.openjiuwen.bus.forwarding.spi.broker.DeliveryFilter;

import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.consumer.MessageSelector;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RocketMQ concrete adapter for {@link BrokerForwardingConsumerPort} (FEAT-013/014, decision
 * packet agent-bus-broker-filtering-spi-completion §7 slice 2).
 *
 * <p>Subscribes a {@code DefaultLitePullConsumer} (group={@code consumerServiceId},
 * topic=resolver(eventType, suffix), filter={@code MessageSelector.bySql(sql92Expression(filter))})
 * and polls param-less, committing per-message (model B ack-after-consume). The broker-agnostic
 * {@link DeliveryFilter} (D3) is translated to a RocketMQ SQL92 expression HERE — the SPI layer
 * never sees SQL (bySql confined to the adapter, mirroring how {@link RocketMqBrokerForwardingProducer}
 * owns the produce-side mapping). The topic is derived from the event type via the injected
 * {@link BrokerTopicResolver} (event-type-driven, decoupled from the opaque routeHandle — Option B).
 *
 * <p><b>Testability seam.</b> {@link MessagePollerFactory} (+ {@link MessagePoller}) isolate the
 * {@code DefaultLitePullConsumer} lifecycle so unit tests inject a fake (no live broker) — the same
 * seam pattern the relay uses ({@link RocketMqBrokerForwardingProducer.MessageSender} for produce).
 * The factory is group-bound lazily at {@link #subscribe}: the consumer-group arrives at subscribe,
 * not construction (§3 "subscribe 懒注册 DefaultLitePullConsumer（group=consumerServiceId）"), so it
 * cannot be pre-constructed like the relay's {@code DefaultMQProducer}. The prod
 * {@code defaultPollerFactory} (live {@code DefaultLitePullConsumer}) lands with the slice-3 IT
 * migration (§6 D4 hard proof) — the real-broker round-trip is an env-guarded IT, not a unit test.
 *
 * <p>Broker native retry is OFF — the agent-bus retry policy (Stage 14) leads; a polled message the
 * receiver rejects is NOT committed, so the broker redelivers it (at-least-once, model B).
 *
 * <p>Authority: {@code docs/architecture/l0/10-governance/review-packets/
 * agent-bus-broker-filtering-spi-completion-decision.md} §7 / §3 (D3/D4/D5/D8/D14);
 * L2 feat-013 §5.2.
 *
 * @since 0.1.0
 */
// scope: forwarding transport.broker — concrete RocketMQ consumer adapter (SPI-licensed, ArchUnit-confined)
public final class RocketMqBrokerForwardingConsumer implements BrokerForwardingConsumerPort {
    private final BrokerTopicResolver resolver;
    private final String suffix;
    private final MessagePollerFactory factory;
    private final long pollWaitMillis;
    private MessagePoller poller;                  // lazily created at first subscribe (group-bound)
    private String consumerServiceId;              // the consumer-group (set at subscribe)
    private final Map<String, MessageExt> inFlight = new ConcurrentHashMap<>(); // tenantId|messageId → ext

    public RocketMqBrokerForwardingConsumer(BrokerTopicResolver resolver, String suffix,
                                            MessagePollerFactory factory, long pollWaitMillis) {
        this.resolver = Objects.requireNonNull(resolver, "resolver is required");
        this.suffix = requireSuffix(suffix);
        this.factory = Objects.requireNonNull(factory, "factory is required");
        this.pollWaitMillis = pollWaitMillis;
    }

    /**
     * Seam that constructs the broker poller for a consumer-group (known at subscribe, not
     * construction — §3 lazy registration). Unit tests inject a fake returning a recording poller;
     * prod injects {@code defaultPollerFactory} (live {@code DefaultLitePullConsumer}, slice-3 IT).
     * Mirrors {@link RocketMqBrokerForwardingProducer.MessageSender} as the injectable broker surface.
     */
    @FunctionalInterface
    public interface MessagePollerFactory {
        /**
         * Construct the broker poller for the given consumer-group.
         *
         * @param consumerGroup the RocketMQ consumer-group (known at subscribe, not construction)
         * @return a {@link MessagePoller} bound to the consumer-group
         */
        MessagePoller pollerFor(String consumerGroup);
    }

    /**
     * Broker poller object (the {@code DefaultLitePullConsumer} surface). {@code subscribe}
     * registers a topic + the SQL92 expression (the prod poller wraps it in
     * {@code MessageSelector.bySql}; the broker filters broker-side, D8); {@code poll} returns the
     * next matching message (empty on timeout); {@code commit} acks (model B); {@code reject} does
     * NOT ack (redelivered); {@code close} shuts the consumer down.
     */
    public interface MessagePoller {
        /**
         * Register a topic + SQL92 expression subscription on this consumer.
         *
         * @param topic the RocketMQ topic to subscribe
         * @param sql92Expression the SQL92 filter expression (broker-side filtering, D8)
         */
        void subscribe(String topic, String sql92Expression);

        /**
         * Poll for the next matching message, blocking up to the timeout.
         *
         * @param timeoutMillis max wait in milliseconds
         * @return the next matching message, or empty on timeout
         */
        Optional<MessageExt> poll(long timeoutMillis);

        /**
         * Ack a polled message (model B ack-after-consume).
         *
         * @param message the polled message to ack
         */
        void commit(MessageExt message);

        /**
         * Reject a polled message — NOT acked, so the broker redelivers (at-least-once).
         *
         * @param message the polled message to reject
         * @param code the failure code (recorded for observability)
         */
        void reject(MessageExt message, ForwardingFailureCode code);

        /**
         * Shut the consumer down (idempotent).
         */
        void close();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Lazily creates the poller on the first call (group={@code consumerServiceId}); subsequent
     * calls accumulate subscriptions on the one consumer-group (RocketMQ multi-subscribe). The
     * event type is resolved to a topic by the injected {@link BrokerTopicResolver}
     * (event-type-driven — the opaque routeHandle is never read here); the filter is translated
     * to SQL92 by {@link #sql92Expression} (D3).
     */
    @Override
    public void subscribe(String consumerServiceId, AgentBusEventType eventType, DeliveryFilter filter) {
        Objects.requireNonNull(consumerServiceId, "consumerServiceId is required");
        Objects.requireNonNull(eventType, "eventType is required");
        Objects.requireNonNull(filter, "filter is required");
        if (poller == null) {
            // §3 lazy registration: the DefaultLitePullConsumer is group-bound and the group arrives at
            // subscribe, so the poller is created HERE (once), not at construction.
            poller = factory.pollerFor(consumerServiceId);
            this.consumerServiceId = consumerServiceId;
        } else {
            // multi-subscribe accumulates subscriptions on the one consumer-group; a different group on the
            // same instance is a wiring error (the consumer-group is fixed at first subscribe).
            if (!this.consumerServiceId.equals(consumerServiceId)) {
                throw new IllegalArgumentException(
                        "consumerServiceId '" + consumerServiceId + "' does not match this consumer ('"
                                + this.consumerServiceId + "')");
            }
            // same consumer-group — multi-subscribe accumulates subscriptions on the one consumer (fall-through).
        }
        String topic = resolver.resolveTopic(eventType, suffix);
        poller.subscribe(topic, sql92Expression(filter));
    }

    @Override
    public Optional<BrokerInboundMessage> poll(long nowMillisEpoch) {
        if (poller == null) {
            // the consumer-group / filter were fixed at subscribe; poll before that is a wiring error
            // (mirrors InMemoryBrokerConsumer — fail fast rather than return a spurious empty).
            throw new IllegalStateException("polled before subscribe");
        }
        Optional<MessageExt> ext = poller.poll(pollWaitMillis);
        if (ext.isEmpty()) {
            return Optional.empty();
        }
        MessageExt m = ext.get();
        // track the in-flight ext so commit / reject can ack / nack the underlying message (model B).
        inFlight.put(inFlightKey(m), m);
        return Optional.of(toInbound(m));
    }

    /**
     * Map a polled {@link MessageExt} (routing user-properties) → broker-agnostic
     * {@link BrokerInboundMessage}; the polling {@code consumerServiceId} is materialised at poll
     * time (ownership until commit/reject), mirroring {@link InMemoryBroker} (T4 hybrid).
     *
     * @param m the polled RocketMQ message (carrying routing user-properties)
     * @return the broker-agnostic inbound message with the dedup/inbox key fields materialised
     */
    private BrokerInboundMessage toInbound(MessageExt m) {
        // P-06: control plane + inlinePayload read back from first-class user properties — the receiver
        // reconstructs control directly, no descriptor decode from payloadRef. payloadRef stays
        // the A2A data reference. Mirrors InMemoryBroker's consume-side mapping.
        String deadlineProp = m.getProperty("deadlineMillisEpoch");
        long deadline = Long.MAX_VALUE; // no deadline / absent (control-only / back-compat)
        if (deadlineProp != null && !deadlineProp.isBlank()) {
            try {
                deadline = Long.parseLong(deadlineProp);
            } catch (NumberFormatException ignored) {
                // a malformed value leaves the no-deadline default; the relay never writes one malformed
            }
        }
        return new BrokerInboundMessage(
                m.getProperty("tenantId"),
                m.getProperty("messageId"),
                m.getProperty("sourceServiceId"),
                m.getProperty("targetServiceId"),
                consumerServiceId,
                m.getProperty("payloadRef"),
                m.getProperty("correlationId"),
                softEventType(m.getProperty("eventType")).orElse(null),
                m.getProperty("traceId"),
                m.getProperty("idempotencyKey"),
                m.getProperty("routeHandle"),
                m.getProperty("capability"),
                deadline,
                m.getProperty("inlinePayload"),
                m.getProperty("originalCaller"));
    }

    /**
     * In-flight key — the inbox dedup key {@code (tenantId, messageId)} (a polled message is owned
     * until commit/reject).
     *
     * @param m the polled RocketMQ message
     * @return the dedup key {@code tenantId|messageId}
     */
    private static String inFlightKey(MessageExt m) {
        return m.getProperty("tenantId") + "|" + m.getProperty("messageId");
    }

    /**
     * In-flight key for a {@link BrokerInboundMessage} (commit / reject look up the polled ext by
     * the same dedup key).
     *
     * @param m the inbound message
     * @return the dedup key {@code tenantId|messageId}
     */
    private static String inFlightKey(BrokerInboundMessage m) {
        return m.tenantId() + "|" + m.messageId();
    }

    /**
     * Validate the hop suffix (non-null, non-blank) for the constructor.
     *
     * @param suffix the hop suffix ({@code req} / {@code deliver} / {@code resp_in} / {@code resp_out})
     * @return the validated suffix
     */
    private static String requireSuffix(String suffix) {
        Objects.requireNonNull(suffix, "suffix is required");
        if (suffix.isBlank()) {
            throw new IllegalArgumentException("suffix must not be blank");
        }
        return suffix;
    }

    /**
     * Tolerantly map an eventType user-property → {@link AgentBusEventType} (null / unknown → empty,
     * mirroring the IT's response-side consumer).
     *
     * @param name the eventType user-property (may be null / blank)
     * @return the matching event type, or empty if null / unknown
     */
    private static Optional<AgentBusEventType> softEventType(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(AgentBusEventType.valueOf(name));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Override
    public void commit(BrokerInboundMessage message) {
        Objects.requireNonNull(message, "message is required");
        // model B ack-after-consume: hand the polled ext to the poller (commitSync); drop it from
        // in-flight so a re-commit is a no-op (idempotent — already-acked messages stay acked).
        MessageExt ext = inFlight.remove(inFlightKey(message));
        if (ext != null) {
            poller.commit(ext);
        }
    }

    @Override
    public void reject(BrokerInboundMessage message, ForwardingFailureCode code) {
        Objects.requireNonNull(message, "message is required");
        Objects.requireNonNull(code, "code is required");
        // NOT committed → the broker redelivers (at-least-once, model B); the code is recorded for
        // observability only. Drop from in-flight so the redelivery re-polls as a fresh message.
        MessageExt ext = inFlight.remove(inFlightKey(message));
        if (ext != null) {
            poller.reject(ext, code);
        }
    }

    @Override
    public void close() {
        // the underlying consumer is shut down via the poller (idempotent — DefaultLitePullConsumer
        // shutdown is re-entrant); null-safe when close precedes subscribe (no poller yet).
        if (poller != null) {
            poller.close();
        }
    }

    @Override
    public boolean supportsBrokerSidePropertyFilter() {
        // RocketMQ SQL92 filters broker-side (D8) — the receiver only ever receives filter-matching
        // messages; the bit surfaces perf (a client-side-only fallback like Kafka would return false).
        return true;
    }

    /**
     * Test-only drain: poll + ack (commit) every queued message WITHOUT constructing a
     * {@link BrokerInboundMessage} — clears malformed leftovers (a message missing the
     * routing user-properties) that would otherwise throw in {@link #toInbound} and block
     * the consumer's poll (the polled-but-unacked message would re-surface every poll).
     * Production messages always carry the routing user-properties (the relay's
     * {@code buildMessage} sets them unconditionally), so this is only needed to clear
     * test-injected / prior-run residue on the shared broker topics. Package-private +
     * not for production use.
     *
     * @param perPollTimeoutMs max poll wait per message, in milliseconds
     */
    void drainAll(long perPollTimeoutMs) {
        if (poller == null) {
            return;
        }
        long deadline = System.currentTimeMillis() + perPollTimeoutMs * 4;
        while (System.currentTimeMillis() < deadline) {
            Optional<MessageExt> ext = poller.poll(perPollTimeoutMs);
            if (ext.isEmpty()) {
                return; // trailing empty poll — queue drained for this consumer-group
            }
            poller.commit(ext.get()); // ack + drop (commitSync acks the polled batch)
        }
    }

    /**
     * Pure mapping: a broker-agnostic {@link DeliveryFilter} → RocketMQ SQL92 expression string
     * (the {@code MessageSelector.bySql} argument). Each {@code requiredProperties} entry becomes a
     * {@code key = 'value'} clause; clauses are AND-joined and keys sorted for a deterministic
     * expression (RocketMQ does not constrain clause order). Single quotes in values are doubled
     * ({@code '} → {@code ''}) per SQL92 string-literal escaping, so a value containing a quote
     * stays well-formed and matches literally. Extracted static + package-private so unit tests
     * pin the mapping without a broker.
     *
     * @param filter the broker-agnostic delivery filter (required)
     * @return the RocketMQ SQL92 expression string (clauses AND-joined)
     */
    static String sql92Expression(DeliveryFilter filter) {
        Objects.requireNonNull(filter, "filter is required");
        // sort keys for a deterministic expression (RocketMQ does not constrain clause order);
        // single quotes in values are doubled per SQL92 string-literal escaping.
        List<String> keys = new ArrayList<>(filter.requiredProperties().keySet());
        Collections.sort(keys);
        List<String> clauses = new ArrayList<>(keys.size());
        for (String key : keys) {
            String value = filter.requiredProperties().get(key);
            clauses.add(key + " = '" + value.replace("'", "''") + "'");
        }
        return String.join(" AND ", clauses);
    }

    /**
     * Production {@link MessagePollerFactory} backed by a live {@link DefaultLitePullConsumer}.
     * Per §3 lazy registration, the consumer is constructed when the factory is invoked at
     * {@link #subscribe} (group={@code consumerServiceId} is known then, not at adapter construction —
     * {@code DefaultLitePullConsumer} is group-bound in its constructor). The consumer is NOT started
     * here — {@link DefaultLitePuller#subscribe} registers the (topic, bySql) subscription and starts
     * the consumer on the first subscribe, so the FIRST subscription is registered BEFORE start (the
     * push-consumer lifecycle RocketMQ expects); subsequent subscribes (multi-topic accumulate) update
     * the subscription post-start (a rebalance picks them up). The real-broker round-trip is the
     * env-guarded IT (slice 3 / §6 D4) — no unit test (a live broker is not a unit). Mirrors
     * {@link RocketMqBrokerForwardingProducer#defaultSender}.
     *
     * @param nameserverAddr the RocketMQ nameserver address (e.g. {@code host:9876})
     * @return a factory that, given a consumer-group, constructs (not starts) a {@link DefaultLitePullConsumer}
     */
    public static MessagePollerFactory defaultPollerFactory(String nameserverAddr) {
        Objects.requireNonNull(nameserverAddr, "nameserverAddr is required");
        if (nameserverAddr.isBlank()) {
            throw new IllegalArgumentException("nameserverAddr must not be blank");
        }
        return consumerGroup -> {
            DefaultLitePullConsumer consumer = new DefaultLitePullConsumer(consumerGroup);
            consumer.setNamesrvAddr(nameserverAddr);
            return new DefaultLitePuller(consumer);
        };
    }

    /**
     * Per-queue precise-ack offset tracker (F1 fix). The no-arg {@code commitSync()} commits the
     * consumer's WHOLE polled position, so a rejected message's offset was swept forward by any
     * later commit on the same queue — the rejected message was never redelivered and its effects
     * stranded. This tracker instead acknowledges explicit offsets per queue and commits only the
     * <b>minimum contiguous acknowledged run</b> ({@code commitSync(Map<MessageQueue, Long>)}): a
     * rejected offset forms a HOLE that stops the run, so the broker's committed offset stays
     * below it and the hole is redelivered (rebalance / re-poll from the committed offset), never
     * skipped. Delivery of an at-or-before-expected offset (fresh assignment resume, broker
     * redelivery, operator offset reset) resets the queue's ack window — the broker's committed
     * offset is authoritative again and redelivered offsets are re-acked on re-processing
     * (idempotent at the relay layer: inbox dedup + outbox deterministic ids).
     */
    static final class QueueOffsetTracker {
        /** Next in-order offset expected per queue (last delivered + 1); null until first delivery. */
        private final Map<MessageQueue, Long> nextExpected = new HashMap<>();

        /**
         * Per-queue delivery-window base: the lowest offset delivered since the window opened
         * (fresh assignment / redelivery / operator reset). The contiguous run is anchored HERE —
         * anchoring at the lowest ACKED offset would sweep a hole when the window's FIRST delivery
         * is the rejected one.
         */
        private final Map<MessageQueue, Long> windowBase = new HashMap<>();

        /** Acked offsets per queue within the window (a rejected offset's absence forms the hole). */
        private final Map<MessageQueue, TreeSet<Long>> acked = new HashMap<>();

        /** Last value committed to the broker per queue (next-consume semantics); null = never. */
        private final Map<MessageQueue, Long> lastCommitted = new HashMap<>();

        /**
         * Record a delivery handed to the worker. An at-or-before-expected offset means the queue
         * was (re)assigned / redelivered / operator-reset — the ack window restarts from here.
         *
         * @param queue  the message queue the message arrived on
         * @param offset the message's queue offset
         */
        synchronized void onDelivered(MessageQueue queue, long offset) {
            Long expected = nextExpected.get(queue);
            if (expected == null || offset < expected) {
                windowBase.put(queue, offset);
                acked.put(queue, new TreeSet<>());
                lastCommitted.remove(queue);
            }
            long tracked = offset;
            if (expected != null) {
                tracked = expected;
            }
            nextExpected.put(queue, Math.max(tracked, offset + 1));
        }

        /**
         * Acknowledge a processed message and return the commit value when it advances the
         * contiguous run: the run walks from the window base over consecutive acked offsets and
         * stops at the first hole (a rejected offset) or the first undelivered offset; the commit
         * value is that stop point (RocketMQ next-consume semantics — everything below it is
         * consumed). A hole STOPS the run below itself, so the broker's committed offset stays
         * at/below the hole and the message is redelivered — never swept past.
         *
         * @param queue  the message queue the message arrived on
         * @param offset the acknowledged message's queue offset
         * @return the offset to commit (next-consume semantics), or empty when the run cannot advance
         */
        synchronized OptionalLong onAcked(MessageQueue queue, long offset) {
            TreeSet<Long> window =
                    acked.computeIfAbsent(queue, q -> new TreeSet<>());
            window.add(offset);
            Long base = windowBase.get(queue);
            Long committed = lastCommitted.get(queue);
            // the run starts at the higher of the window base and the last committed offset —
            // everything below the last commit is already consumed, whatever the base says
            long anchor;
            if (committed != null) {
                anchor = committed;
            } else if (base != null) {
                anchor = base;
            } else {
                anchor = offset;
            }
            long runEnd = anchor;
            while (window.contains(runEnd)) {
                runEnd++;
            }
            if (committed != null && runEnd <= committed) {
                return OptionalLong.empty();
            }
            window.headSet(runEnd).clear();
            lastCommitted.put(queue, runEnd);
            return OptionalLong.of(runEnd);
        }

        /**
         * Record a rejection: the offset is NOT acknowledged, leaving a hole at it — the
         * contiguous run stops at the hole, so the broker's committed offset stays at/below it
         * and the message is redelivered (never swept past, unlike the no-arg
         * {@code commitSync()} this tracker replaces). Redelivery of the hole re-opens the
         * window via {@link #onDelivered} and the re-ack advances past it.
         *
         * @param queue  the message queue the message arrived on
         * @param offset the rejected message's queue offset
         */
        synchronized void onRejected(MessageQueue queue, long offset) {
            // no state change — the offset's absence from the acked set IS the hole
        }
    }

    /**
     * {@link MessagePoller} over a {@link DefaultLitePullConsumer}. {@code subscribe} wraps the SQL92
     * string in {@link MessageSelector#bySql} (D3 — bySql adapter-confined) and starts the consumer on
     * the first call (subscribe-before-start — the first subscription is registered before start);
     * {@code poll} blocks up to {@code timeoutMillis} for the next message (LitePull returns a batch —
     * drained one-at-a-time so the adapter's per-message poll contract holds); {@code commit} acks the
     * message's exact offset via the {@link QueueOffsetTracker} — only the minimum contiguous acked run
     * per queue is committed ({@code commitSync(Map)}), so a rejected message's offset is never swept
     * past (F1 fix; the no-arg {@code commitSync()} committed the WHOLE polled position); {@code reject}
     * leaves a hole (no ack) and the broker redelivers; {@code close} shuts the consumer down (idempotent).
     */
    static final class DefaultLitePuller implements MessagePoller {
        private final DefaultLitePullConsumer consumer;
        private final Queue<MessageExt> drained = new LinkedList<>(); // LitePull batch → one-at-a-time drain
        private final QueueOffsetTracker offsets = new QueueOffsetTracker();
        private volatile boolean started;

        DefaultLitePuller(DefaultLitePullConsumer consumer) {
            this.consumer = Objects.requireNonNull(consumer, "consumer is required");
        }

        @Override
        public void subscribe(String topic, String sql92Expression) {
            try {
                // register the subscription BEFORE start on the first call (the push-consumer lifecycle
                // RocketMQ expects; subscribe-after-start can miss the first rebalance → no queues assigned).
                consumer.subscribe(topic, MessageSelector.bySql(sql92Expression));
                if (!started) {
                    started = true;
                    consumer.start();
                }
            } catch (MQClientException e) {
                throw new IllegalStateException("DefaultLitePullConsumer.subscribe/start failed topic=" + topic, e);
            }
        }

        @Override
        public Optional<MessageExt> poll(long timeoutMillis) {
            if (drained.isEmpty()) {
                List<MessageExt> batch = consumer.poll(timeoutMillis); // blocks up to timeout; null-safe
                if (batch != null && !batch.isEmpty()) {
                    drained.addAll(batch);
                }
            }
            MessageExt next = drained.poll();
            if (next != null) {
                // F1: track delivery so a redelivery / reassignment / offset reset resets the
                // queue's ack window (the broker's committed offset is authoritative again).
                offsets.onDelivered(queueOf(next), next.getQueueOffset());
            }
            return Optional.ofNullable(next);
        }

        @Override
        public void commit(MessageExt message) {
            // F1 precise ack: commit only the minimum contiguous acked run of this queue via
            // commitSync(Map) — a rejected offset forms a hole that stops the run, so it is never
            // swept past (the no-arg commitSync() committed the WHOLE polled position). persist=true
            // matches the previous no-arg semantics (broker-persisted offset).
            OptionalLong commitOffset =
                    offsets.onAcked(queueOf(message), message.getQueueOffset());
            if (commitOffset.isPresent()) {
                consumer.commitSync(Collections.singletonMap(queueOf(message), commitOffset.getAsLong()),
                        true);
            }
        }

        @Override
        public void reject(MessageExt message, ForwardingFailureCode code) {
            // no native reject — do NOT ack → the tracker leaves a hole at this offset, the
            // contiguous run stops below it and the broker's committed offset never passes it:
            // the message is redelivered (at-least-once) instead of being swept past (F1). The
            // code is recorded by the caller (observability), not re-passed to the broker.
            offsets.onRejected(queueOf(message), message.getQueueOffset());
        }

        /**
         * The {@link org.apache.rocketmq.common.message.MessageQueue} a polled message arrived on
         * (topic + broker name + queue id) — the per-queue precise-ack key.
         *
         * @param message the polled RocketMQ message
         * @return its queue identity
         */
        private static MessageQueue queueOf(MessageExt message) {
            return new MessageQueue(message.getTopic(), message.getBrokerName(), message.getQueueId());
        }

        @Override
        public void close() {
            consumer.shutdown(); // idempotent
        }
    }
}
