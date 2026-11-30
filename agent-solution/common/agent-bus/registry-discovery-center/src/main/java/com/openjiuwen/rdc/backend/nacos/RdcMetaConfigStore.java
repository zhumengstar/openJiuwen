/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.alibaba.nacos.api.config.listener.Listener;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;

/**
 * Self-managed meta config store of the nacos backend (FEAT-048 L2 §3.5/§5.3):
 * the instance attributes Nacos 3.2.4 cannot carry (weight, maxConcurrency,
 * region, frameworkType, the routing facts) live in per-instance config
 * dataIds under a dedicated group, alongside the RDC-managed card snapshot
 * and the tenant card directory. Reads are subscription-backed — every
 * tracked dataId gets a config listener feeding a local snapshot, so steady
 * state D1/D2/D3/D4 reads never round-trip to Nacos.
 *
 * <p>Data placement:
 * <ul>
 *   <li>instance meta — {@code {prefix}/{tenantId}/{agentId}/{instanceId}}</li>
 *   <li>card snapshot (byte-exact rawJson) — {@code {prefix}/{tenantId}/{agentId}/_card}</li>
 *   <li>tenant card directory — {@code {prefix}/{tenantId}/_directory}</li>
 * </ul>
 *
 * @since 0.1.0 (2026)
 */
public class RdcMetaConfigStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String CARD_SUFFIX = "_card";

    private static final String DIRECTORY_SUFFIX = "_directory";

    private static final String SEGMENT_PATTERN = "[A-Za-z0-9._-]+";

    private final NacosNamespaceClients clients;

    private final String dataIdPrefix;

    private final String group;

    private final ConcurrentMap<String, String> snapshot = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, Listener> listeners = new ConcurrentHashMap<>();

    /**
     * Builds the store over the per-tenant client supplier.
     *
     * @param clients the tenant-scoped Nacos clients
     * @param dataIdPrefix the configured dataId prefix (e.g. {@code rdc-meta})
     * @param group the dedicated meta config group (e.g. {@code OPENJIWEN_RDC_META})
     */
    public RdcMetaConfigStore(NacosNamespaceClients clients, String dataIdPrefix, String group) {
        this.clients = clients;
        this.dataIdPrefix = dataIdPrefix;
        this.group = group;
    }

    /**
     * One instance's routing facts and attributes — everything the unified
     * API must answer that the Nacos 3.2.4 endpoint model cannot carry.
     *
     * @param tenantId tenant of the instance
     * @param agentId agent of the instance
     * @param serviceId logical service id (defaults to agentId)
     * @param agentName card display name
     * @param instanceId derived stable instance identifier
     * @param endpointUrl physical endpoint URL
     * @param address registered address
     * @param port registered port
     * @param endpointPath A2A endpoint path
     * @param routeKey server-side route key
     * @param weight routing weight
     * @param maxConcurrency per-instance concurrency ceiling
     * @param region deployment region, or null
     * @param frameworkType framework identifier, or null
     * @param contractVersion contract version
     * @param capabilityVersion capability version
     * @param registeredAt registration instant (ISO-8601)
     */
    public record InstanceMeta(String tenantId, String agentId, String serviceId, String agentName,
            String instanceId, String endpointUrl, String address, int port, String endpointPath, String routeKey,
            int weight, int maxConcurrency, String region, String frameworkType, String contractVersion,
            String capabilityVersion, String registeredAt) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Agent-level card snapshot view (byte-exact rawJson, survives instance removal).
     *
     * @param agentId the agent identifier
     * @param agentName the card display name (equals the agentId)
     * @param rawJson the original agent card JSON
     */
    public record CardSnapshotView(String agentId, String agentName, String rawJson) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Publishes one instance's meta payload (registration write order step:
     * meta before naming).
     *
     * @param meta the full instance payload
     */
    public void publishInstanceMeta(InstanceMeta meta) {
        String dataId = instanceMetaId(meta.tenantId(), meta.agentId(), meta.instanceId());
        publish(meta.tenantId(), dataId, serialize(meta));
    }

    /**
     * Reads one instance's meta payload.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param instanceId derived instance identifier
     * @return the payload, or empty when absent
     */
    public Optional<InstanceMeta> readInstanceMeta(String tenantId, String agentId, String instanceId) {
        String content = read(tenantId, instanceMetaId(tenantId, agentId, instanceId));
        if (content == null || content.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readValue(content, InstanceMeta.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable instance meta payload at '" + dataIdPrefix + "'", e);
        }
    }

    /**
     * Removes one instance's meta payload.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param instanceId derived instance identifier
     */
    public void removeInstanceMeta(String tenantId, String agentId, String instanceId) {
        remove(tenantId, instanceMetaId(tenantId, agentId, instanceId));
    }

    /**
     * Publishes (or refreshes) the byte-exact card snapshot; the dataId
     * content is the raw card JSON itself so D2/D3 echo it verbatim.
     *
     * @param tenantId tenant
     * @param agentId agent (equals the card name)
     * @param rawJson the original agent card JSON
     */
    public void publishCardSnapshot(String tenantId, String agentId, String rawJson) {
        publish(tenantId, cardId(tenantId, agentId), rawJson);
    }

    /**
     * Reads the card snapshot.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @return the snapshot, or empty when the agent has no card
     */
    public Optional<CardSnapshotView> readCardSnapshot(String tenantId, String agentId) {
        String rawJson = read(tenantId, cardId(tenantId, agentId));
        if (rawJson == null || rawJson.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new CardSnapshotView(agentId, cardName(agentId, rawJson), rawJson));
    }

    /**
     * Inserts or refreshes one agent entry in the tenant card directory
     * (read-modify-write of a single agentId → agentName mapping).
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param agentName card display name
     */
    public void upsertDirectoryEntry(String tenantId, String agentId, String agentName) {
        String dataId = directoryId(tenantId);
        TreeMap<String, String> directory = readDirectory(tenantId, dataId);
        directory.put(agentId, agentName);
        publish(tenantId, dataId, serializeDirectory(directory));
    }

    /**
     * Reads the tenant card directory ids, sorted ascending (D3 keyset order).
     *
     * @param tenantId tenant
     * @return the sorted agentIds; empty when the directory does not exist yet
     */
    public List<String> readDirectoryIds(String tenantId) {
        return List.copyOf(readDirectory(tenantId, directoryId(tenantId)).keySet());
    }

    /**
     * Builds the instance meta dataId:
     * {@code {prefix}:{tenantId}:{agentId}:{instanceId}}. The colon separator
     * is one of the Nacos config dataId valid characters ({@code _-.:}), so
     * the hierarchy stays a single flat dataId.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param instanceId derived instance identifier
     * @return the dataId
     */
    String instanceMetaId(String tenantId, String agentId, String instanceId) {
        return dataIdPrefix + ":" + segment(tenantId) + ":" + segment(agentId) + ":" + segment(instanceId);
    }

    private String cardId(String tenantId, String agentId) {
        return dataIdPrefix + ":" + segment(tenantId) + ":" + segment(agentId) + ":" + CARD_SUFFIX;
    }

    private String directoryId(String tenantId) {
        return dataIdPrefix + ":" + segment(tenantId) + ":" + DIRECTORY_SUFFIX;
    }

    /**
     * Publishes through to Nacos and records the subscription snapshot.
     *
     * @param tenantId tenant owning the dataId
     * @param dataId the dataId
     * @param content the payload
     */
    private void publish(String tenantId, String dataId, String content) {
        try {
            boolean ok = clients.forTenant(tenantId).configService().publishConfig(dataId, group, content);
            if (!ok) {
                throw new IllegalStateException("Nacos config publish rejected dataId '" + dataId + "'");
            }
        } catch (com.alibaba.nacos.api.exception.NacosException e) {
            throw new IllegalStateException("Nacos config publish failed for dataId '" + dataId + "'", e);
        }
        snapshot.put(dataId, content);
        attachListener(tenantId, dataId);
    }

    private String read(String tenantId, String dataId) {
        String cached = snapshot.get(dataId);
        if (cached != null) {
            return cached;
        }
        String content;
        try {
            content = clients.forTenant(tenantId).configService().getConfig(dataId, group, 3_000L);
        } catch (com.alibaba.nacos.api.exception.NacosException e) {
            throw new IllegalStateException("Nacos config read failed for dataId '" + dataId + "'", e);
        }
        if (content != null) {
            snapshot.put(dataId, content);
            attachListener(tenantId, dataId);
        }
        return content;
    }

    private void remove(String tenantId, String dataId) {
        try {
            clients.forTenant(tenantId).configService().removeConfig(dataId, group);
        } catch (com.alibaba.nacos.api.exception.NacosException e) {
            throw new IllegalStateException("Nacos config removal failed for dataId '" + dataId + "'", e);
        }
        snapshot.remove(dataId);
        Listener listener = listeners.remove(dataId);
        if (listener != null) {
            try {
                clients.forTenant(tenantId).configService().removeListener(dataId, group, listener);
            } catch (com.alibaba.nacos.api.exception.runtime.NacosRuntimeException | IllegalStateException e) {
                // best-effort listener cleanup; the snapshot entry is already gone
            }
        }
    }

    private void attachListener(String tenantId, String dataId) {
        if (listeners.putIfAbsent(dataId, new SnapshotListener(dataId)) == null) {
            try {
                clients.forTenant(tenantId).configService().addListener(dataId, group, listeners.get(dataId));
            } catch (com.alibaba.nacos.api.exception.NacosException e) {
                listeners.remove(dataId);
                throw new IllegalStateException("Nacos config subscribe failed for dataId '" + dataId + "'", e);
            }
        }
    }

    private TreeMap<String, String> readDirectory(String tenantId, String dataId) {
        String content = read(tenantId, dataId);
        TreeMap<String, String> directory = new TreeMap<>();
        if (content == null || content.isBlank()) {
            return directory;
        }
        try {
            JsonNode root = MAPPER.readTree(content);
            if (root != null) {
                root.fieldNames().forEachRemaining(name -> directory.put(name, root.get(name).asText()));
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable card directory payload at '" + dataId + "'", e);
        }
        return directory;
    }

    private String serializeDirectory(TreeMap<String, String> directory) {
        try {
            return MAPPER.writeValueAsString(directory);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize the card directory", e);
        }
    }

    private String serialize(InstanceMeta meta) {
        try {
            return MAPPER.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize the instance meta payload", e);
        }
    }

    private static String cardName(String agentId, String rawJson) {
        try {
            JsonNode root = MAPPER.readTree(rawJson);
            JsonNode name = root == null ? null : root.get("name");
            return name != null && name.isTextual() ? name.asText() : agentId;
        } catch (JsonProcessingException e) {
            return agentId;
        }
    }

    private static String segment(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("meta dataId segment must not be blank");
        }
        if (!value.matches(SEGMENT_PATTERN)) {
            throw new IllegalArgumentException("meta dataId segment must match " + SEGMENT_PATTERN + ": " + value);
        }
        return value;
    }

    /**
     * Feeds Nacos config pushes into the local snapshot (L2 §3.5
     * subscription-based reading).
     */
    private final class SnapshotListener implements Listener {
        private final String dataId;

        private SnapshotListener(String dataId) {
            this.dataId = dataId;
        }

        @Override
        public void receiveConfigInfo(String configInfo) {
            if (configInfo == null || configInfo.isBlank()) {
                snapshot.remove(dataId);
                return;
            }
            snapshot.put(dataId, configInfo);
        }

        @Override
        public Executor getExecutor() {
            return null;
        }
    }

    /**
     * Read-only exposure of the tracked snapshot size (observability/tests).
     *
     * @return the number of locally tracked dataIds
     */
    int trackedSnapshotSize() {
        return snapshot.size();
    }

    /**
     * Read-only view of tracked dataIds (observability/tests).
     *
     * @return the tracked dataId list
     */
    List<String> trackedDataIds() {
        return new ArrayList<>(snapshot.keySet());
    }

    /**
     * Read-only map view (observability/tests).
     *
     * @return the snapshot map
     */
    Map<String, String> snapshotView() {
        return Map.copyOf(snapshot);
    }
}
