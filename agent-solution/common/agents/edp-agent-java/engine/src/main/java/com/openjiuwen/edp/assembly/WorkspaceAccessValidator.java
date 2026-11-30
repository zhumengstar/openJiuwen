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

package com.openjiuwen.edp.assembly;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 跨实例工作空间访问校验器（设计文档 §3.5 运行期路径校验）.
 *
 * <p>工具执行时校验目标路径是否在当前实例工作空间根目录内。
 * 超出范围则抛出 {@code EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS}。</p>
 *
 * @since 2026-01-01
 */
public final class WorkspaceAccessValidator {
    private WorkspaceAccessValidator() {
    }

    /**
     * 校验目标路径是否在当前实例工作空间根目录内.
     *
     * @param targetPath     工具执行目标路径（可能为相对路径）
     * @param workspaceRoot  当前实例工作空间根目录（绝对路径）
     * @throws IllegalStateException 目标路径超出当前实例工作空间范围
     */
    public static void validate(String targetPath, String workspaceRoot) {
        if (targetPath == null || targetPath.isEmpty()) {
            return;
        }
        if (workspaceRoot == null || workspaceRoot.isEmpty()) {
            return;
        }

        Path resolved = Paths.get(workspaceRoot).resolve(targetPath).normalize();
        Path root = Paths.get(workspaceRoot).normalize();

        if (!resolved.startsWith(root)) {
            throw new IllegalStateException(
                    "EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS: target path '"
                            + targetPath + "' is outside the current instance workspace '"
                            + workspaceRoot + "' (normalized path: " + resolved + ")");
        }
    }
}
