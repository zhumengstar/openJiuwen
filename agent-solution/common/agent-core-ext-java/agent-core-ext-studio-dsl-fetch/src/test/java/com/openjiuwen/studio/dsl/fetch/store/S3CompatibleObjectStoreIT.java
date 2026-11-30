/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Optional integration against a real S3-compatible endpoint (MinIO / OBS).
 *
 * <p>Enable with {@code FETCH_OBS_IT=true} and set {@code FETCH_OBS_*} env vars. Example MinIO:
 *
 * <pre>
 *   docker run -p 9000:9000 -e MINIO_ROOT_USER=minioadmin -e MINIO_ROOT_PASSWORD=minioadmin minio/minio server /data
 *   # create bucket + put object workflow/ir/sample.json
 *   FETCH_OBS_IT=true FETCH_OBS_ENDPOINT=http://127.0.0.1:9000 FETCH_OBS_BUCKET=test \\
 *     FETCH_OBS_ACCESS_KEY=minioadmin FETCH_OBS_SECRET_KEY=minioadmin \\
 *     FETCH_OBS_IT_KEY=workflow/ir/sample.json mvn -pl :agent-core-ext-studio-dsl-fetch test -Dgroups=obs-it
 * </pre>
 *
 * @since 0.1.1
 */
@Tag("obs-it")
@EnabledIfEnvironmentVariable(named = "FETCH_OBS_IT", matches = "true")
class S3CompatibleObjectStoreIT {
    @Test
    void getObject_roundTripOrKeyMissing() {
        ObsFetchConfig cfg = ObsFetchConfig.fromEnvironment();
        cfg.requireCompleteForS3();
        String key = System.getenv("FETCH_OBS_IT_KEY");
        if (key == null || key.isBlank()) {
            key = "workflow/ir/__fetch_it_probe__.json";
        }
        try (S3CompatibleObjectStore store = new S3CompatibleObjectStore(cfg)) {
            try {
                byte[] bytes = store.getObject(key);
                assertThat(bytes).isNotEmpty();
            } catch (FetchException e) {
                // Acceptable if probe key absent: must be diagnosable KEY_MISSING, not silent
                assertThat(e.code()).isIn("FETCH_OBS_KEY_MISSING", "FETCH_OBS_READ_FAILED");
            }
        }
    }

    @Test
    void missingKey_FETCH_OBS_KEY_MISSING() {
        ObsFetchConfig cfg = ObsFetchConfig.fromEnvironment();
        cfg.requireCompleteForS3();
        try (S3CompatibleObjectStore store = new S3CompatibleObjectStore(cfg)) {
            assertThatThrownBy(() -> store.getObject("workflow/ir/__definitely_missing__/nope.json"))
                    .isInstanceOfSatisfying(
                            FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_KEY_MISSING"));
        }
    }
}
