/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Core dispatches provider calls by method name and parameter name, using the keys the core sandbox operations
 * send. These tests pin the generic providers to those keys.
 *
 * @since 0.1.3
 */
class ProviderContractTest {
    private static final List<String> READ = List.of("path", "mode", "head", "tail", "lineRange", "encoding",
            "chunkSize", "options");

    private static final List<String> WRITE = List.of("path", "content", "mode", "prependNewline", "appendNewline",
            "append", "createIfNotExist", "permissions", "encoding", "options");

    private static final List<String> UPLOAD = List.of("localPath", "targetPath", "overwrite", "createParentDirs",
            "preservePermissions", "chunkSize", "options");

    private static final List<String> DOWNLOAD = List.of("sourcePath", "localPath", "overwrite", "createParentDirs",
            "preservePermissions", "chunkSize", "options");

    private static final List<String> COMMAND = List.of("command", "cwd", "timeoutSeconds", "environment",
            "options");

    private static final List<String> CODE = List.of("code", "language", "timeoutSeconds", "environment", "cwd",
            "options");

    @Test
    void shellProviderMethodsMatchCoreOperationKeys() {
        assertParameters(ConnectorShellProvider.class, Map.of(
                "executeCmd", COMMAND,
                "executeCmdStream", COMMAND,
                "executeCmdBackground", List.of("command", "cwd", "environment", "grace", "shellType")));
    }

    @Test
    void fsProviderMethodsMatchCoreOperationKeys() {
        assertParameters(ConnectorFsProvider.class, Map.of(
                "readFile", READ,
                "readFileStream", READ,
                "writeFile", WRITE,
                "uploadFile", UPLOAD,
                "uploadFileStream", UPLOAD,
                "downloadFile", DOWNLOAD,
                "downloadFileStream", DOWNLOAD,
                "listFiles", List.of("path", "recursive", "maxDepth", "sortBy", "sortDescending", "fileTypes",
                        "options"),
                "listDirectories", List.of("path", "recursive", "maxDepth", "sortBy", "sortDescending", "options"),
                "searchFiles", List.of("path", "pattern", "excludePatterns")));
    }

    @Test
    void codeProviderMethodsMatchCoreOperationKeys() {
        assertParameters(ConnectorCodeProvider.class, Map.of("executeCode", CODE, "executeCodeStream", CODE));
    }

    @Test
    void providersOverrideEveryProtocolMethod() {
        for (Class<?> provider : List.of(ConnectorShellProvider.class, ConnectorFsProvider.class,
                ConnectorCodeProvider.class)) {
            for (Method method : provider.getSuperclass().getDeclaredMethods()) {
                if (Modifier.isPublic(method.getModifiers()) && !method.getName().startsWith("get")) {
                    assertThat(declared(provider, method)).as(provider.getSimpleName() + "." + method.getName())
                            .isPresent();
                }
            }
        }
    }

    private static void assertParameters(Class<?> provider, Map<String, List<String>> expected) {
        expected.forEach((name, keys) -> {
            Method widest = Arrays.stream(provider.getMethods()).filter(method -> method.getName().equals(name))
                    .max((left, right) -> Integer.compare(left.getParameterCount(), right.getParameterCount()))
                    .orElseThrow(() -> new AssertionError("missing " + name));
            assertThat(Arrays.stream(widest.getParameters()).map(Parameter::getName).toList()).as(name)
                    .isEqualTo(keys);
            assertThat(widest.getDeclaringClass()).as(name).isEqualTo(provider);
        });
    }

    private static Optional<Method> declared(Class<?> provider, Method method) {
        try {
            return Optional.of(provider.getDeclaredMethod(method.getName(), method.getParameterTypes()));
        } catch (NoSuchMethodException ex) {
            return Optional.empty();
        }
    }
}
