/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime.transport.broker.rocketmq;

import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;

import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Load driver for the MANUAL multi-instance relay E2E (930 需求 §6) — NON-CI, env-guarded.
 *
 * <p>Produces well-formed hop1 request messages (P-06 first-class control plane, complete —
 * the relay rejects incomplete control planes as poison) directly onto
 * {@code ascend_bus_invocation_req}, so relay-instance verification (load sharing / crash
 * takeover / lease attribution) does not depend on gateway + RDC + runtime being up. The
 * relay side under test is the real deployed code path; only the load SOURCE is a harness.
 *
 * <p>Enable: {@code RELAY_LOAD_DRIVER=1 ROCKETMQ_NAMESERVER=localhost:9876} env vars.
 * Knobs (system properties): {@code load.count} (messages; {@code -1} = run for
 * {@code load.seconds} with a 200ms pause between sends), {@code load.prefix} (optional
 * fixed messageId prefix for cross-checking SQL; default random per run — every run's rows
 * are attributable via {@code message_id LIKE 'eb-<prefix>%'}).
 */
@EnabledIfEnvironmentVariable(named = "RELAY_LOAD_DRIVER", matches = ".+")
class RelayLoadDriverTest {
    private static final Logger log = LoggerFactory.getLogger(RelayLoadDriverTest.class);

    private static final String TOPIC_REQ = "ascend_bus_invocation_req";
    private static final String TENANT = "tenant-a";
    private static final String SOURCE = "it-gateway-2hop";
    private static final String TARGET = "it-runtime-2hop";
    private static final String TRACE = "0123456789abcdef0123456789abcdef";

    private final String prefix = System.getProperty("load.prefix",
            "mi-" + UUID.randomUUID().toString().substring(0, 8) + "-");

    @Test
    void produceHop1Load() throws Exception {
        int count = Integer.getInteger("load.count", 20);
        long seconds = Long.getLong("load.seconds", -1L);
        int threads = Integer.getInteger("load.threads", 1);
        String nameserver = System.getenv("ROCKETMQ_NAMESERVER");
        long start = System.currentTimeMillis();

        DefaultMQProducer producer = new DefaultMQProducer("load-driver-" + prefix);
        producer.setNamesrvAddr(nameserver);
        producer.start();
        try {
            if (threads <= 1) {
                int sent = runSends(producer, count, seconds);
                log.info("[LOAD-DONE] prefix={} sent={} threads=1 costMs={}",
                        prefix, sent, System.currentTimeMillis() - start);
            } else {
                java.util.concurrent.ExecutorService pool =
                        new java.util.concurrent.ThreadPoolExecutor(threads, threads, 0L,
                                java.util.concurrent.TimeUnit.MILLISECONDS,
                                new java.util.concurrent.LinkedBlockingQueue<>());
                java.util.concurrent.atomic.AtomicInteger total = new java.util.concurrent.atomic.AtomicInteger();
                int perThread = (count < 0 ? Integer.MAX_VALUE / 2 : count) / threads;
                long deadline = seconds < 0 ? Long.MAX_VALUE : System.currentTimeMillis() + seconds * 1000L;
                java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        int sent = 0;
                        while ((count < 0 && System.currentTimeMillis() < deadline)
                                || (count >= 0 && total.get() < count)) {
                            sendHop1(producer, prefix + "-" + Thread.currentThread().getId() + "-" + sent);
                            total.incrementAndGet();
                            sent++;
                            if (seconds >= 0) {
                                Thread.sleep(200L);
                            }
                        }
                        return sent;
                    }));
                }
                for (java.util.concurrent.Future<?> f : futures) {
                    f.get();
                }
                pool.shutdown();
                log.info("[LOAD-DONE] prefix={} sent={} threads={} costMs={}",
                        prefix, total.get(), threads, System.currentTimeMillis() - start);
            }
        } finally {
            producer.shutdown();
        }
    }

    private int runSends(DefaultMQProducer producer, int count, long seconds) throws Exception {
        int sent = 0;
        long deadline = seconds < 0 ? Long.MAX_VALUE : System.currentTimeMillis() + seconds * 1000L;
        while (sent < count || (count < 0 && System.currentTimeMillis() < deadline)) {
            sendHop1(producer, prefix + sent);
            sent++;
            if (seconds >= 0) {
                Thread.sleep(200L);
            }
        }
        return sent;
    }

    /**
     * Mirrors RealBrokerTwoHopRelayIntegrationTest.sendHop1 — complete first-class control plane.
     *
     * @param producer the driver producer
     * @param messageId the unique hop1 message id
     * @throws Exception when the send does not return SEND_OK
     */
    private void sendHop1(DefaultMQProducer producer, String messageId) throws Exception {
        Message msg = new Message(TOPIC_REQ, null, messageId,
                ("target=" + TARGET).getBytes(StandardCharsets.UTF_8));
        msg.putUserProperty("tenantId", TENANT);
        msg.putUserProperty("messageId", messageId);
        msg.putUserProperty("sourceServiceId", SOURCE);
        msg.putUserProperty("targetServiceId", TARGET);
        msg.putUserProperty("correlationId", "corr-" + messageId);
        msg.putUserProperty("eventType", AgentBusEventType.CLIENT_INVOCATION_REQUESTED.name());
        msg.putUserProperty("traceId", TRACE);
        msg.putUserProperty("idempotencyKey", "idem-" + messageId);
        msg.putUserProperty("routeHandle", "invocation");
        msg.putUserProperty("capability", "a2a");
        msg.putUserProperty("originalCaller", SOURCE);
        SendResult result = producer.send(msg);
        if (result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("send not OK: " + result.getSendStatus() + " " + messageId);
        }
    }
}
