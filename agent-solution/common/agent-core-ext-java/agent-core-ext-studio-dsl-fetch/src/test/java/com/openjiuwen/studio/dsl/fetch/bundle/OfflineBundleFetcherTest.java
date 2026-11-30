/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.bundle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;
import com.openjiuwen.studio.dsl.fetch.store.ObjectStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Offline bundle fetch edge cases (workflow id sanitize collision).
 *
 * @since 0.1.1
 */
class OfflineBundleFetcherTest {
    @TempDir
    Path tmp;

    @Test
    void fetch_rejectsSanitizedWorkflowIdCollision() throws Exception {
        Path storeRoot = tmp.resolve("obs");
        Files.createDirectories(storeRoot.resolve("workflow/ir"));
        byte[] irBytes = "{\"schemaVersion\":\"0.6.0\",\"components\":[]}".getBytes(StandardCharsets.UTF_8);
        Files.write(storeRoot.resolve("workflow/ir/a_slash.json"), irBytes);
        Files.write(storeRoot.resolve("workflow/ir/a_us.json"), irBytes);

        Path export = tmp.resolve("export.jsonl");
        Files.writeString(
                export,
                """
                {"resource_type":"workflow","metadata":{"id":"a/b","ir_path":"workflow/ir/a_slash.json"}}
                {"resource_type":"workflow","metadata":{"id":"a_b","ir_path":"workflow/ir/a_us.json"}}
                """,
                StandardCharsets.UTF_8);

        ObjectStore store =
                key -> {
                    try {
                        return Files.readAllBytes(storeRoot.resolve(key));
                    } catch (java.io.IOException e) {
                        throw new FetchException("FETCH_OBS_KEY_MISSING", "missing " + key, e);
                    }
                };
        OfflineBundleFetcher fetcher = new OfflineBundleFetcher(store, false);
        Path bundle = tmp.resolve("bundle");
        assertThatThrownBy(() -> fetcher.fetch(export, bundle))
                .isInstanceOfSatisfying(
                        FetchException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("FETCH_WORKFLOW_ID_CONFLICT");
                            assertThat(ex.getMessage()).contains("a/b").contains("a_b");
                        });
    }

    @Test
    void fetch_controllerRowResolvesIdFromMetadataAgentId() throws Exception {
        Path storeRoot = tmp.resolve("obs");
        Files.createDirectories(storeRoot.resolve("controller/ir"));
        byte[] irBytes =
                "{\"schemaVersion\":\"0.6.0\",\"agentId\":\"agent-1\",\"components\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
        Files.write(storeRoot.resolve("controller/ir/agent-1.json"), irBytes);

        Path export = tmp.resolve("export.jsonl");
        Files.writeString(
                export,
                """
                {"resource_type":"controller","metadata":{"agent_id":"agent-1","ir_path":"controller/ir/agent-1.json"}}
                """,
                StandardCharsets.UTF_8);

        ObjectStore store =
                key -> {
                    try {
                        return Files.readAllBytes(storeRoot.resolve(key));
                    } catch (java.io.IOException e) {
                        throw new FetchException("FETCH_OBS_KEY_MISSING", "missing " + key, e);
                    }
                };
        OfflineBundleFetcher fetcher = new OfflineBundleFetcher(store, false);
        OfflineBundleFetcher.FetchResult result = fetcher.fetch(export, tmp.resolve("bundle"));

        assertThat(result.rows()).hasSize(1);
        OfflineBundleFetcher.FetchedRow row = result.rows().get(0);
        assertThat(row.resourceId()).isEqualTo("agent-1");
        assertThat(row.resourceType()).isEqualTo("controller");
        assertThat(row.localRelative()).isEqualTo("ir/agent-1.json");
        assertThat(tmp.resolve("bundle").resolve("ir/agent-1.json")).exists();
    }

    @Test
    void fetch_agentRowResolvesIdFromMetadataAgentId() throws Exception {
        Path storeRoot = tmp.resolve("obs");
        Files.createDirectories(storeRoot.resolve("agent/ir"));
        byte[] irBytes =
                "{\"schemaVersion\":\"0.6.0\",\"agentId\":\"agent-2\",\"components\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
        Files.write(storeRoot.resolve("agent/ir/agent-2.json"), irBytes);

        Path export = tmp.resolve("export.jsonl");
        Files.writeString(
                export,
                """
                {"resource_type":"agent","metadata":{"agent_id":"agent-2","ir_path":"agent/ir/agent-2.json"}}
                """,
                StandardCharsets.UTF_8);

        ObjectStore store =
                key -> {
                    try {
                        return Files.readAllBytes(storeRoot.resolve(key));
                    } catch (java.io.IOException e) {
                        throw new FetchException("FETCH_OBS_KEY_MISSING", "missing " + key, e);
                    }
                };
        OfflineBundleFetcher fetcher = new OfflineBundleFetcher(store, false);
        OfflineBundleFetcher.FetchResult result = fetcher.fetch(export, tmp.resolve("bundle"));

        assertThat(result.rows()).hasSize(1);
        OfflineBundleFetcher.FetchedRow row = result.rows().get(0);
        assertThat(row.resourceId()).isEqualTo("agent-2");
        assertThat(row.resourceType()).isEqualTo("agent");
        assertThat(row.localRelative()).isEqualTo("ir/agent-2.json");
        assertThat(tmp.resolve("bundle").resolve("ir/agent-2.json")).exists();
    }

    @Test
    void fetch_controllerRowMissingAgentIdFailsWithWorkflowIdMissing() throws Exception {
        Path export = tmp.resolve("export.jsonl");
        Files.writeString(
                export,
                """
                {"resource_type":"controller","metadata":{"ir_path":"controller/ir/agent-1.json"}}
                """,
                StandardCharsets.UTF_8);

        ObjectStore store = key -> {
            throw new FetchException("FETCH_OBS_KEY_MISSING", "missing " + key);
        };
        OfflineBundleFetcher fetcher = new OfflineBundleFetcher(store, false);
        Path bundle = tmp.resolve("bundle");
        assertThatThrownBy(() -> fetcher.fetch(export, bundle))
                .isInstanceOfSatisfying(
                        FetchException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("FETCH_WORKFLOW_ID_MISSING");
                            assertThat(ex.getMessage()).contains("agent_id");
                        });
    }
}
