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
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * LLD Feat-Func-028 §5.2: chunk classification must depend only on Part content
 * fields — never on message-level, Task-level, metadata, filename, mediaType or
 * state fields (LLD §1.4 / §7.2 EdpaA2aNoTaskFieldOverrideTest).
 */
class EdpaA2aNoTaskFieldOverrideTest {
    private final EdpaA2aChunkClassifier classifier = new EdpaA2aChunkClassifier();

    @Test
    void metadataDoesNotAffectEmptyArtifact() {
        Artifact empty = Artifact.builder().artifactId("a")
                .parts(List.of(new TextPart("")))
                .metadata(Map.of("filename", "report.pdf", "mediaType", "application/pdf",
                        "state", "COMPLETED", "intent_id", "i-1"))
                .build();
        assertThat(classifier.classify(empty)).isEqualTo(FRONTEND_ONLY);
    }

    @Test
    void metadataDoesNotAffectNonEmptyArtifact() {
        Artifact nonEmpty = Artifact.builder().artifactId("a")
                .parts(List.of(new TextPart("x")))
                .metadata(Map.of("agentEvent", "true", "state", "WORKING"))
                .build();
        assertThat(classifier.classify(nonEmpty)).isEqualTo(EDPA_PROCESS);
    }

    @Test
    void artifactNameAndDescriptionIgnored() {
        Artifact named = Artifact.builder().artifactId("a").name("chunk").description("desc")
                .parts(List.of(new TextPart(""))).build();
        assertThat(classifier.classify(named)).isEqualTo(FRONTEND_ONLY);
    }
}
