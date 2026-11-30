/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Unit tests for filesystem and S3-compatible object stores.
 *
 * @since 0.1.1
 */
class ObjectStoreTest {
    @TempDir
    Path tmp;

    @Test
    void obsConfig_incomplete_FETCH_OBS_UNAVAILABLE() {
        ObsFetchConfig cfg = new ObsFetchConfig("http://localhost:9000", "us-east-1", "ak", null, "b");
        assertThat(cfg.isComplete()).isFalse();
        assertThatThrownBy(cfg::requireCompleteForS3)
                .isInstanceOfSatisfying(
                        FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_UNAVAILABLE"));
    }

    @Test
    void factory_obsRoot_usesFilesystemStub() throws Exception {
        Path key = tmp.resolve("workflow/ir/a.json");
        Files.createDirectories(key.getParent());
        Files.writeString(key, "{\"ok\":true}", StandardCharsets.UTF_8);
        ObjectStore store = ObjectStoreFactory.create(tmp, null);
        assertThat(store).isInstanceOf(FilesystemObjectStore.class);
        assertThat(new String(store.getObject("workflow/ir/a.json"), StandardCharsets.UTF_8))
                .contains("\"ok\":true");
    }

    @Test
    void filesystem_missingKey_FETCH_OBS_KEY_MISSING() {
        FilesystemObjectStore store = new FilesystemObjectStore(tmp);
        assertThatThrownBy(() -> store.getObject("missing.json"))
                .isInstanceOfSatisfying(
                        FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_KEY_MISSING"));
    }

    @Test
    void s3_getObject_success() {
        S3Client client = mock(S3Client.class);
        byte[] payload = "{\"schemaVersion\":\"0.6.0\"}".getBytes(StandardCharsets.UTF_8);
        when(client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenReturn(ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), payload));
        S3CompatibleObjectStore store = new S3CompatibleObjectStore(client, "bucket");
        assertThat(store.getObject("workflow/ir/x.json")).isEqualTo(payload);
    }

    @Test
    void s3_noSuchKey_FETCH_OBS_KEY_MISSING() {
        S3Client client = mock(S3Client.class);
        when(client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().message("gone").build());
        S3CompatibleObjectStore store = new S3CompatibleObjectStore(client, "bucket");
        assertThatThrownBy(() -> store.getObject("workflow/ir/missing.json"))
                .isInstanceOfSatisfying(
                        FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_KEY_MISSING"));
    }

    @Test
    void s3_forbidden_FETCH_OBS_READ_FAILED() {
        S3Client client = mock(S3Client.class);
        when(client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(403).message("denied").build());
        S3CompatibleObjectStore store = new S3CompatibleObjectStore(client, "bucket");
        assertThatThrownBy(() -> store.getObject("workflow/ir/x.json"))
                .isInstanceOfSatisfying(
                        FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_READ_FAILED"));
    }

    @Test
    void s3_unreachable_FETCH_OBS_UNAVAILABLE() {
        S3Client client = mock(S3Client.class);
        when(client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(SdkClientException.create("connection refused"));
        S3CompatibleObjectStore store = new S3CompatibleObjectStore(client, "bucket");
        assertThatThrownBy(() -> store.getObject("workflow/ir/x.json"))
                .isInstanceOfSatisfying(
                        FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_UNAVAILABLE"));
    }

    @Test
    void s3_construct_incompleteConfig() {
        assertThatThrownBy(
                        () ->
                                new S3CompatibleObjectStore(
                                        new ObsFetchConfig(null, "us-east-1", "ak", "sk", "b")))
                .isInstanceOfSatisfying(
                        FetchException.class, ex -> assertThat(ex.code()).isEqualTo("FETCH_OBS_UNAVAILABLE"));
    }
}
