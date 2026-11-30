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

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;

import java.util.Collection;
import java.util.Map;

/**
 * Classifies artifact chunks by their Part content fields only
 * (LLD Feat-Func-028 §5.2): if any of {@code text} / {@code data} / {@code file}
 * is non-empty the chunk is {@link EdpaA2aChunkDisposition#EDPA_PROCESS};
 * otherwise {@link EdpaA2aChunkDisposition#FRONTEND_ONLY}.
 *
 * <p>Judgment NEVER consults message-level, Task-level, metadata, filename,
 * mediaType or state fields (LLD §1.4). The A2A SDK 1.0.0.Final has no RawPart;
 * unknown future Part types are conservatively classified as
 * {@code EDPA_PROCESS} so business content is never lost (LLD §7.3).</p>
 *
 * @since 0.1.2
 */
public final class EdpaA2aChunkClassifier {
    /**
     * Classifies an artifact by its Part content fields.
     *
     * @param artifact the artifact to classify (may be {@code null})
     * @return {@code EDPA_PROCESS} when any Part content field is non-empty,
     *         {@code FRONTEND_ONLY} otherwise
     */
    public EdpaA2aChunkDisposition classify(Artifact artifact) {
        if (artifact == null || artifact.parts() == null) {
            return EdpaA2aChunkDisposition.FRONTEND_ONLY;
        }
        for (Part<?> part : artifact.parts()) {
            if (part == null) {
                continue;
            }
            if (part instanceof TextPart textPart) {
                if (textPart.text() != null && !textPart.text().isBlank()) {
                    return EdpaA2aChunkDisposition.EDPA_PROCESS;
                }
            } else if (part instanceof DataPart dataPart) {
                if (dataPart.data() != null && !isEmptyValue(dataPart.data())) {
                    return EdpaA2aChunkDisposition.EDPA_PROCESS;
                }
            } else if (part instanceof FilePart filePart) {
                if (filePart.file() != null
                        && !(filePart.file() instanceof FileWithBytes fileWithBytes
                        && isEmptyValue(fileWithBytes.bytes()))) {
                    return EdpaA2aChunkDisposition.EDPA_PROCESS;
                }
            } else {
                // 未知/未来 Part 类型（含 LLD 提及的 raw）：内容不可判定，保守归 EDPA_PROCESS。
                return EdpaA2aChunkDisposition.EDPA_PROCESS;
            }
        }
        return EdpaA2aChunkDisposition.FRONTEND_ONLY;
    }

    private static boolean isEmptyValue(Object value) {
        if (value instanceof String s) {
            return s.isBlank();
        }
        if (value instanceof Map<?, ?> m) {
            return m.isEmpty();
        }
        if (value instanceof Collection<?> c) {
            return c.isEmpty();
        }
        return false;
    }
}
