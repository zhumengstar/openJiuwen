/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.a2agateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkClassifier;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkDisposition;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Chunk 归属判定交叉验证（F 族）：全空 → FRONTEND_ONLY、任一内容字段非空 →
 * EDPA_PROCESS、判定不读 filename/mediaType/metadata、null Part 跳过不 NPE。
 * 与错误面/终态面/出站 wire 面交叉，多面验证 chunk 归属契约。
 */
class EdpaA2aGatewayChunkRoutingTest {
    private final EdpaA2aChunkClassifier classifier = new EdpaA2aChunkClassifier();

    private static Artifact artifactWith(List<Part<?>> parts) {
        return Artifact.builder().artifactId("a-1").parts(parts).build();
    }

    @Test
    void nullArtifactIsFrontendOnly() {
        assertThat(classifier.classify(null)).isEqualTo(EdpaA2aChunkDisposition.FRONTEND_ONLY);
    }

    @Test
    void allEmptyPartsIsFrontendOnly() {
        Artifact allEmpty = artifactWith(List.<Part<?>>of(
                new TextPart("   "),
                new DataPart(Map.of()),
                new FilePart(new FileWithBytes("d.txt", "text/plain", ""))));
        assertThat(classifier.classify(allEmpty)).isEqualTo(EdpaA2aChunkDisposition.FRONTEND_ONLY);
    }

    @Test
    void nonEmptyTextPartIsEdpaProcess() {
        assertThat(classifier.classify(artifactWith(List.of(new TextPart("理财方案")))))
                .isEqualTo(EdpaA2aChunkDisposition.EDPA_PROCESS);
    }

    @Test
    void nonEmptyDataPartIsEdpaProcess() {
        assertThat(classifier.classify(artifactWith(List.of(new DataPart(Map.of("intent", "wealth"))))))
                .isEqualTo(EdpaA2aChunkDisposition.EDPA_PROCESS);
    }

    @Test
    void nonEmptyFileBytesIsEdpaProcess() {
        assertThat(classifier.classify(artifactWith(List.of(
                new FilePart(new FileWithBytes("d.txt", "text/plain", "aGVsbG8="))))))
                .isEqualTo(EdpaA2aChunkDisposition.EDPA_PROCESS);
    }

    @Test
    void fileWithUriIsEdpaProcess() {
        assertThat(classifier.classify(artifactWith(List.of(
                new FilePart(new FileWithUri("r.pdf", "application/pdf", "https://example.com/r.pdf"))))))
                .isEqualTo(EdpaA2aChunkDisposition.EDPA_PROCESS);
    }

    @Test
    void anyNonEmptyAmongMultiplePartsIsEdpaProcess() {
        Artifact multi = artifactWith(List.<Part<?>>of(
                new TextPart(""),
                new DataPart(Map.of("k", "v"))));
        assertThat(classifier.classify(multi)).isEqualTo(EdpaA2aChunkDisposition.EDPA_PROCESS);
    }

    @Test
    void nullPartIsSkippedWithoutNpe() {
        List<Part<?>> withNull = new ArrayList<>();
        withNull.add(null);
        withNull.add(new TextPart(""));
        assertThat(classifier.classify(artifactWith(withNull)))
                .isEqualTo(EdpaA2aChunkDisposition.FRONTEND_ONLY);
    }

    @Test
    void doesNotConsultMetadataForClassification() {
        // 内容全空，但 metadata 带有业务标识——判定仍应只看 Part 内容字段
        Artifact withMetadata = Artifact.builder().artifactId("a-1")
                .parts(List.<Part<?>>of(new TextPart("")))
                .metadata(Map.of("business", "important"))
                .build();
        assertThat(classifier.classify(withMetadata)).isEqualTo(EdpaA2aChunkDisposition.FRONTEND_ONLY);
    }
}