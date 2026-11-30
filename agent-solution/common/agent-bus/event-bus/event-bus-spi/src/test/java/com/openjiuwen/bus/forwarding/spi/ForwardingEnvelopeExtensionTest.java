/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract test for the FEAT-013+014 additive extension of
 * {@link ForwardingEnvelope}: the new {@code eventType} /
 * {@code sourceServiceId} / {@code targetServiceId} components, their
 * compact-constructor validation, and the preserved tenant + payloadRef
 * invariants.
 *
 * <p>Authority: {@code architecture/L2-Low-Level-Design/agent-bus/
 * feat-013-client-invocation-event-forwarding.md §2.3.1}.
 */
@Tag("smoke")
class ForwardingEnvelopeExtensionTest {
    private static final String TENANT = "tenant-a";

    /**
     * Minimal valid envelope (CONTROL_ONLY, no payloadRef).
     *
     * @param eventType the event-type discriminator
     * @param sourceServiceId the source service identity
     * @param targetServiceId the target service identity
     * @return a minimal valid {@link ForwardingEnvelope} with the given additive fields
     */
    private static ForwardingEnvelope envelope(AgentBusEventType eventType,
                                               String sourceServiceId,
                                               String targetServiceId) {
        return new ForwardingEnvelope(
                new ForwardingMessageId("msg-1"),
                eventType,
                TENANT,
                "trace-1",
                "corr-1",
                "idem-1",
                new ForwardingRouteHandle("route-1", TENANT),
                "cap-1",
                sourceServiceId,
                targetServiceId,
                Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.CONTROL_ONLY,
                null);
    }

    @Test
    void exposes_the_three_additive_fields() {
        ForwardingEnvelope e = envelope(
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED, "src-1", "tgt-1");
        assertThat(e.eventType()).isEqualTo(AgentBusEventType.CLIENT_INVOCATION_REQUESTED);
        assertThat(e.sourceServiceId()).isEqualTo("src-1");
        assertThat(e.targetServiceId()).isEqualTo("tgt-1");
    }

    @Test
    void compact_constructor_rejects_null_event_type() {
        assertThatThrownBy(() -> envelope(null, "src-1", "tgt-1"))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("eventType");
    }

    @Test
    void compact_constructor_rejects_null_source_service_id() {
        assertThatThrownBy(() -> envelope(
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED, null, "tgt-1"))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("sourceServiceId");
    }

    @Test
    void compact_constructor_rejects_blank_source_service_id() {
        assertThatThrownBy(() -> envelope(
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED, "  ", "tgt-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceServiceId");
    }

    @Test
    void compact_constructor_rejects_null_target_service_id() {
        assertThatThrownBy(() -> envelope(
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED, "src-1", null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("targetServiceId");
    }

    @Test
    void compact_constructor_rejects_blank_target_service_id() {
        assertThatThrownBy(() -> envelope(
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED, "src-1", "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetServiceId");
    }

    @Test
    void tenant_invariant_is_preserved_tenant_mismatch_rejected() {
        // routeHandle tenantScope "tenant-other" != envelope tenantId "tenant-a"
        assertThatThrownBy(() -> new ForwardingEnvelope(
                new ForwardingMessageId("msg-tm"),
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED,
                TENANT,
                "trace-tm", "corr-tm", "idem-tm",
                new ForwardingRouteHandle("route-1", "tenant-other"),
                "cap-tm", "src-tm", "tgt-tm", Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.CONTROL_ONLY, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenant_mismatch");
    }

    @Test
    void data_bearing_requires_payload_ref_or_inline_payload() {
        // P-06: DATA_BEARING requires a payloadRef (large/multimodal bodies, 2a) OR an inlinePayload
        // (small body, 2b); neither is a control-descriptor token. Both absent → rejected.
        assertThatThrownBy(() -> new ForwardingEnvelope(
                new ForwardingMessageId("msg-db"),
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED,
                TENANT, "trace-db", "corr-db", "idem-db",
                new ForwardingRouteHandle("route-1", TENANT),
                "cap-db", "src-db", "tgt-db", Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.DATA_BEARING, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payloadRef or inlinePayload");
        // a small body may inline (2b) with no payloadRef — the body is NOT dropped at the envelope
        ForwardingEnvelope inline = new ForwardingEnvelope(
                new ForwardingMessageId("msg-db-il"),
                AgentBusEventType.CLIENT_INVOCATION_REQUESTED,
                TENANT, "trace-il", "corr-il", "idem-il",
                new ForwardingRouteHandle("route-1", TENANT),
                "cap-il", "src-il", "tgt-il", Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.DATA_BEARING, null, "inline-body");
        assertThat(inline.inlinePayload()).isEqualTo("inline-body");
        assertThat(inline.payloadRef()).isNull();
    }

    @Test
    void data_bearing_envelope_with_payload_ref_constructs() {
        ForwardingEnvelope e = new ForwardingEnvelope(
                new ForwardingMessageId("msg-db2"),
                AgentBusEventType.A2A_CALL_REQUESTED,
                TENANT, "trace-db2", "corr-db2", "idem-db2",
                new ForwardingRouteHandle("route-1", TENANT),
                "cap-db2", "src-db2", "tgt-db2", Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.DATA_BEARING, "ref://payload/123");
        assertThat(e.carriesPayloadRef()).isTrue();
        assertThat(e.eventType()).isEqualTo(AgentBusEventType.A2A_CALL_REQUESTED);
        assertThat(e.sourceServiceId()).isEqualTo("src-db2");
        assertThat(e.targetServiceId()).isEqualTo("tgt-db2");
    }
}
