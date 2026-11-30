/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.a2a.gateway;

import static com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkDisposition.EDPA_PROCESS;
import static com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkDisposition.FRONTEND_ONLY;
import static org.assertj.core.api.Assertions.assertThat;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * LLD Feat-Func-028 §5.2: artifact chunk classification — EDPA_PROCESS only
 * for chunks with non-empty text/data/file content, FRONTEND_ONLY otherwise.
 */
class EdpaA2aChunkClassifierTest {
    private final EdpaA2aChunkClassifier classifier = new EdpaA2aChunkClassifier();

    private static Artifact artifact(List<Part<?>> parts) {
        return Artifact.builder().artifactId("art-1").parts(parts).build();
    }

    @Test
    void allEmptyPartsAreFrontendOnly() {
        assertThat(classifier.classify(artifact(List.of(new TextPart(""), new DataPart(Map.of()),
                new FilePart(new FileWithBytes("application/pdf", "f.pdf", ""))))))
                .isEqualTo(FRONTEND_ONLY);
    }

    @Test
    void blankTextPartIsFrontendOnly() {
        assertThat(classifier.classify(artifact(List.of(new TextPart("   "))))).isEqualTo(FRONTEND_ONLY);
    }

    @Test
    void nonBlankTextPartIsEdpaProcess() {
        assertThat(classifier.classify(artifact(List.of(new TextPart("推荐理财"))))).isEqualTo(EDPA_PROCESS);
    }

    @Test
    void nonEmptyDataPartIsEdpaProcess() {
        assertThat(classifier.classify(artifact(List.of(new DataPart(Map.of("intent", "wealth"))))))
                .isEqualTo(EDPA_PROCESS);
    }

    @Test
    void filePartWithContentIsEdpaProcess() {
        assertThat(classifier.classify(artifact(List.of(new FilePart(new FileWithBytes(
                "application/pdf", "report.pdf", "aGVsbG8="))))))
                .isEqualTo(EDPA_PROCESS);
    }

    @Test
    void fileWithUriOnlyIsEdpaProcess() {
        // url 载荷附件（FileWithUri）非空 → EDPA_PROCESS，与 raw 载荷（FileWithBytes）分量区分
        assertThat(classifier.classify(artifact(List.of(new FilePart(new FileWithUri(
                "application/pdf", "report.pdf", "https://example.com/report.pdf"))))))
                .isEqualTo(EDPA_PROCESS);
    }

    @Test
    void anyNonEmptyPartMarksWholeArtifactEdpaProcess() {
        assertThat(classifier.classify(artifact(List.of(new TextPart(""), new TextPart("业务内容")))))
                .isEqualTo(EDPA_PROCESS);
    }

    @Test
    void nullPartIsSkipped() {
        assertThat(classifier.classify(artifact(Arrays.asList(new TextPart(""), null)))).isEqualTo(FRONTEND_ONLY);
        assertThat(classifier.classify(artifact(Arrays.asList(null, new TextPart("x"))))).isEqualTo(EDPA_PROCESS);
    }

    @Test
    void nullArtifactOrEmptyPartsIsFrontendOnly() {
        // SDK 1.0.0.Final Artifact 构造器强制 parts 非空（IllegalArgumentException），
        // 空 parts 在 public API 上不可构造，此处仅可测 classify(null)。
        assertThat(classifier.classify(null)).isEqualTo(FRONTEND_ONLY);
    }

    @Test
    void unknownPartTypeIsConservativelyEdpaProcess() {
        // Part<T> 是空标记接口：匿名实现类不是 TextPart/DataPart/FilePart，
        // 必然落入 else 分支验证「内容不可判定 → 保守 EDPA_PROCESS」。
        Part<Object> unknown = new Part<>() {
        };
        assertThat(classifier.classify(artifact(List.of(unknown)))).isEqualTo(EDPA_PROCESS);
    }
}
