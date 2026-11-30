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

package com.openjiuwen.edp.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.openjiuwen.edp.assembly.WorkspaceAccessValidator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * EdpaExtHandler 工作空间校验集成测试（设计文档 §7.4 CrossInstanceWorkspaceAccessTest 补充）.
 *
 * <p>验证 {@link EdpaExtHandler} 中 {@code extractTargetPath} 路径提取逻辑，
 * 以及 {@code executeAgent}/{@code executeAgentStreaming} 在工具执行参数指向
 * 跨实例工作空间路径时正确抛出 {@code EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS}。</p>
 *
 * <p>{@link WorkspaceAccessValidator} 的纯路径校验逻辑由
 * {@code CrossInstanceWorkspaceAccessTest} 覆盖，本测试聚焦 Handler 层集成。</p>
 */
@DisplayName("EdpaExtHandler 工作空间校验集成测试")
class EdpaExtHandlerWorkspaceValidationTest {
    private static final String WS_ROOT_A = "/data/workspaces/code-assistant";
    private static final String WS_ROOT_B = "/data/workspaces/data-assistant";

    // ========== extractTargetPath 路径提取逻辑 ==========

    /**
     * 通过反射调用 EdpaExtHandler.extractTargetPath（private 方法）.
     *
     * @param handler 目标 EdpaExtHandler 实例
     * @param inputs  runner inputs 映射
     * @return extractTargetPath 方法返回的目标路径字符串
     * @throws Exception 反射调用时可能抛出的异常
     */
    private String invokeExtractTargetPath(EdpaExtHandler handler, Map<String, Object> inputs) throws Exception {
        Method method = EdpaExtHandler.class.getDeclaredMethod("extractTargetPath", Map.class);
        method.setAccessible(true);
        Object result = method.invoke(handler, inputs);
        if (result instanceof Optional) {
            @SuppressWarnings("unchecked")
            Optional<String> optional = (Optional<String>) result;
            return optional.orElse(null);
        }
        if (result instanceof String) {
            return (String) result;
        }
        throw new IllegalStateException("extractTargetPath 返回了意外类型: " + result);
    }

    @Test
    @DisplayName("extractTargetPath — file_path 键优先提取")
    void extractTargetPath_filePathKey() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "/data/workspaces/code-assistant/src/App.java");
        inputs.put("query", "read file");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("/data/workspaces/code-assistant/src/App.java", result);
    }

    @Test
    @DisplayName("extractTargetPath — filepath 键（下划线变体）提取")
    void extractTargetPath_filepathKey() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("filepath", "docs/guide.md");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("docs/guide.md", result);
    }

    @Test
    @DisplayName("extractTargetPath — path 键提取")
    void extractTargetPath_pathKey() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("path", "/tmp/config.yml");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("/tmp/config.yml", result);
    }

    @Test
    @DisplayName("extractTargetPath — workspace 键提取")
    void extractTargetPath_workspaceKey() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("workspace", "/data/workspaces/test");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("/data/workspaces/test", result);
    }

    @Test
    @DisplayName("extractTargetPath — 多路径键同时存在时按优先级返回（file_path > filepath > path > workspace）")
    void extractTargetPath_priorityOrder() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "/first");
        inputs.put("filepath", "/second");
        inputs.put("path", "/third");
        inputs.put("workspace", "/fourth");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("/first", result);
    }

    @Test
    @DisplayName("extractTargetPath — 无路径键时返回 null")
    void extractTargetPath_noPathKey_returnsNull() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("query", "hello");
        inputs.put("conversation_id", "conv-123");

        String result = invokeExtractTargetPath(handler, inputs);
        assertNull(result);
    }

    @Test
    @DisplayName("extractTargetPath — null inputs 返回 null")
    void extractTargetPath_nullInputs_returnsNull() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        String result = invokeExtractTargetPath(handler, null);
        assertNull(result);
    }

    @Test
    @DisplayName("extractTargetPath — 空字符串路径值跳过，继续查找下一个键")
    void extractTargetPath_emptyStringSkipped() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "");
        inputs.put("path", "/actual/path");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("/actual/path", result);
    }

    @Test
    @DisplayName("extractTargetPath — 非字符串值跳过（如 Integer）")
    void extractTargetPath_nonStringValueSkipped() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", 12345);
        inputs.put("path", "/string/path");

        String result = invokeExtractTargetPath(handler, inputs);
        assertEquals("/string/path", result);
    }

    // ========== executeAgent 跨实例路径拒绝 ==========

    /**
     * 通过反射调用 EdpaExtHandler.executeAgent（protected 方法）.
     *
     * @param handler 目标 EdpaExtHandler 实例
     * @param inputs  runner inputs 映射
     * @param session 会话对象
     * @return 反射调用结果
     * @throws Exception 反射调用时可能抛出的异常
     */
    private Object invokeExecuteAgent(EdpaExtHandler handler, Map<String, Object> inputs, Object session)
            throws Exception {
        Method method = EdpaExtHandler.class.getDeclaredMethod("executeAgent", Map.class, Object.class);
        method.setAccessible(true);
        try {
            return method.invoke(handler, inputs, session);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException("反射调用失败", cause);
        }
    }

    /**
     * 通过反射调用 EdpaExtHandler.executeAgentStreaming（protected 方法）.
     *
     * @param handler 目标 EdpaExtHandler 实例
     * @param inputs  runner inputs 映射
     * @param session 会话对象
     * @return 反射调用结果
     * @throws Exception 反射调用时可能抛出的异常
     */
    private Object invokeExecuteAgentStreaming(EdpaExtHandler handler, Map<String, Object> inputs, Object session)
            throws Exception {
        Method method = EdpaExtHandler.class.getDeclaredMethod(
                "executeAgentStreaming", Map.class, Object.class, List.class);
        method.setAccessible(true);
        try {
            return method.invoke(handler, inputs, session, null);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException("反射调用失败", cause);
        }
    }

    /**
     * 通过反射设置 EdpaExtHandler.instanceWorkspacePath（private 字段）.
     *
     * @param handler 目标 EdpaExtHandler 实例
     * @param path    要设置的工作空间路径
     * @throws Exception 反射调用时可能抛出的异常
     */
    private void setInstanceWorkspacePath(EdpaExtHandler handler, String path) throws Exception {
        var field = EdpaExtHandler.class.getDeclaredField("instanceWorkspacePath");
        field.setAccessible(true);
        field.set(handler, path);
    }

    @Test
    @DisplayName("executeAgent — 跨实例工作空间路径 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void executeAgent_crossInstancePath_throws() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        setInstanceWorkspacePath(handler, WS_ROOT_A);

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", WS_ROOT_B + "/secret.txt");
        inputs.put("query", "read file");

        Throwable thrown = null;
        try {
            invokeExecuteAgent(handler, inputs, null);
            fail("Should throw EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS");
        } catch (IllegalStateException e) {
            thrown = e;
        }

        assertNotNull(thrown);
        assertTrue(thrown.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
        assertTrue(thrown.getMessage().contains(WS_ROOT_B));
    }

    @Test
    @DisplayName("executeAgentStreaming — 跨实例工作空间路径 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void executeAgentStreaming_crossInstancePath_throws() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        setInstanceWorkspacePath(handler, WS_ROOT_A);

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("path", WS_ROOT_B + "/data.csv");
        inputs.put("query", "process data");

        Throwable thrown = null;
        try {
            invokeExecuteAgentStreaming(handler, inputs, null);
            fail("Should throw EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS");
        } catch (IllegalStateException e) {
            thrown = e;
        }

        assertNotNull(thrown);
        assertTrue(thrown.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
    }

    @Test
    @DisplayName("executeAgent — 路径遍历逃逸当前工作空间 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void executeAgent_pathTraversal_throws() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        setInstanceWorkspacePath(handler, WS_ROOT_A);

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "../../../etc/passwd");
        inputs.put("query", "read file");

        try {
            invokeExecuteAgent(handler, inputs, null);
            fail("Should throw EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
        }
    }

    @Test
    @DisplayName("executeAgent — 同实例工作空间内路径 → 不抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS（可能因 ThreadLocal 缺失抛其他异常）")
    void executeAgent_sameInstancePath_noCrossInstanceException() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        setInstanceWorkspacePath(handler, WS_ROOT_A);

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "src/main/App.java");
        inputs.put("query", "read file");

        try {
            invokeExecuteAgent(handler, inputs, null);
            // super.executeAgent 可能正常返回（不太可能）或抛 ThreadLocal 相关异常
            // 关键断言：不抛 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS
        } catch (IllegalStateException e) {
            assertFalse(e.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"),
                    "Same-instance path should not trigger cross-instance access error: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("executeAgent — instanceWorkspacePath 为 null（单实例模式）→ 不触发跨实例校验")
    void executeAgent_nullWorkspacePath_skipsValidation() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        // 不设置 instanceWorkspacePath，保持 null（单实例兼容）

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "/any/path/outside/workspace");
        inputs.put("query", "read file");

        try {
            invokeExecuteAgent(handler, inputs, null);
            // super.executeAgent 可能抛 ThreadLocal 异常
        } catch (IllegalStateException e) {
            assertFalse(e.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"),
                    "Single-instance mode (workspacePath=null) should not trigger "
                            + "cross-instance validation: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("executeAgent — 无路径参数 → 不触发跨实例校验")
    void executeAgent_noPathParam_skipsValidation() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        setInstanceWorkspacePath(handler, WS_ROOT_A);

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("query", "hello world");
        // 不包含 file_path/filepath/path/workspace 键

        try {
            invokeExecuteAgent(handler, inputs, null);
        } catch (IllegalStateException e) {
            assertFalse(e.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"),
                    "无路径参数不应触发跨实例校验: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("executeAgentStreaming — 路径遍历到其他实例工作空间 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void executeAgentStreaming_pathTraversalToOtherInstance_throws() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        setInstanceWorkspacePath(handler, WS_ROOT_A);

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("workspace", "../data-assistant/secret.txt");
        inputs.put("query", "read file");

        try {
            invokeExecuteAgentStreaming(handler, inputs, null);
            fail("Should throw EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
        }
    }

    @Test
    @DisplayName("executeAgentStreaming — instanceWorkspacePath 为 null（单实例模式）→ 不触发跨实例校验")
    void executeAgentStreaming_nullWorkspacePath_skipsValidation() throws Exception {
        EdpaExtHandler handler = new EdpaExtHandler(new Object());
        // 不设置 instanceWorkspacePath

        Map<String, Object> inputs = new HashMap<>();
        inputs.put("file_path", "/any/path");
        inputs.put("query", "test");

        try {
            invokeExecuteAgentStreaming(handler, inputs, null);
        } catch (IllegalStateException e) {
            assertFalse(e.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"),
                    "Single-instance mode should not trigger cross-instance validation: " + e.getMessage());
        }
    }
}
