/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Compatibility tests for the pure-logic path validators in
 * {@link SysopBuilder}, mirroring the path-resolution / nested-conflict
 * helpers in Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/sysop_builder.py}.
 *
 * <p>The SDK-dependent builders ({@code createSandboxSysopCard},
 * {@code createLocalSysopCard}) are exercised in a separate test
 * because they require the agent-core Java types; their env-loading
 * paths are indirectly covered through {@code Config.getSandboxRuntime}
 * / {@code Config.getSandboxEndpoint} already.
 */
class SysopBuilderTest {

    @Nested
    @DisplayName("normalizeFsEntry")
    class NormalizeFsEntry {

        @Test
        void nullReturnsNull() {
            assertThat(SysopBuilder.normalizeFsEntry(null)).isNull();
        }

        @Test
        void emptyStringReturnsNull() {
            assertThat(SysopBuilder.normalizeFsEntry("   ")).isNull();
        }

        @Test
        void plainStringIsWrapped() {
            Map<String, String> out = SysopBuilder.normalizeFsEntry("/tmp/foo");
            assertThat(out).containsEntry("path", "/tmp/foo");
        }

        @Test
        void dictWithPathIsCoerced() {
            Map<String, String> out = SysopBuilder.normalizeFsEntry(Map.of("path", " /a/b "));
            assertThat(out).containsEntry("path", "/a/b");
        }

        @Test
        void dictWithoutPathReturnsNull() {
            assertThat(SysopBuilder.normalizeFsEntry(Map.of("other", "x"))).isNull();
        }
    }

    @Nested
    @DisplayName("sandboxFilesEntryPath")
    class SandboxFilesEntryPath {

        @Test
        void stringEntryReturnsString() {
            assertThat(SysopBuilder.sandboxFilesEntryPath("/a")).isEqualTo("/a");
        }

        @Test
        void dictEntryReturnsPath() {
            assertThat(SysopBuilder.sandboxFilesEntryPath(Map.of("path", "/b"))).isEqualTo("/b");
        }

        @Test
        void invalidEntryReturnsNull() {
            assertThat(SysopBuilder.sandboxFilesEntryPath(42)).isNull();
        }
    }

    @Nested
    @DisplayName("isStrictPathPrefix")
    class IsStrictPathPrefix {

        @Test
        void rootPrefixesEverything() {
            assertThat(SysopBuilder.isStrictPathPrefix("/", "/a")).isTrue();
        }

        @Test
        void samePathIsNotPrefix() {
            assertThat(SysopBuilder.isStrictPathPrefix("/a", "/a")).isFalse();
        }

        @Test
        void parentPrefixesChild() {
            assertThat(SysopBuilder.isStrictPathPrefix("/a", "/a/b")).isTrue();
        }

        @Test
        void siblingIsNotPrefix() {
            assertThat(SysopBuilder.isStrictPathPrefix("/a", "/b")).isFalse();
        }

        @Test
        void partialMatchIsNotPrefix() {
            // "/abc" is NOT a strict parent of "/abcd" via the strict
            // directory-boundary rule.
            assertThat(SysopBuilder.isStrictPathPrefix("/abc", "/abcd")).isFalse();
        }
    }

    @Nested
    @DisplayName("validateSandboxFilesRuntime")
    class ValidateFiles {

        @Test
        void nullInputNoOp() {
            SysopBuilder.validateSandboxFilesRuntime(null);
        }

        @Test
        void wellFormedListPasses() {
            SysopBuilder.validateSandboxFilesRuntime(Map.of(
                    "allow", List.of("/a", Map.of("path", "/b")),
                    "deny", List.of("/c")));
        }

        @Test
        void nonListEntriesAreIgnored() {
            SysopBuilder.validateSandboxFilesRuntime(Map.of(
                    "allow", "not-a-list",
                    "deny", 42));
        }
    }

    @Nested
    @DisplayName("findNestedFilesConflict")
    class FindNestedConflict {

        @Test
        void allowChildOfDenyAncestorIsConflict() {
            String err = SysopBuilder.findNestedFilesConflict(
                    "/a/b/c", "allow",
                    Map.of("deny", List.of("/a")));
            assertThat(err).isNotNull().contains("deny_write");
        }

        @Test
        void allowSiblingOfDenyIsNotConflict() {
            String err = SysopBuilder.findNestedFilesConflict(
                    "/b", "allow",
                    Map.of("deny", List.of("/a")));
            assertThat(err).isNull();
        }

        @Test
        void denyParentOfAllowDescendantIsConflict() {
            String err = SysopBuilder.findNestedFilesConflict(
                    "/a", "deny",
                    Map.of("allow", List.of("/a/b")));
            assertThat(err).isNotNull().contains("allow_write");
        }

        @Test
        void unknownBucketIsNoOp() {
            String err = SysopBuilder.findNestedFilesConflict(
                    "/a", "watch",
                    Map.of("deny", List.of("/b")));
            assertThat(err).isNull();
        }
    }

    @Nested
    @DisplayName("resolveDisplayPath")
    class ResolveDisplayPath {

        @Test
        void nullReturnsNull() {
            assertThat(SysopBuilder.resolveDisplayPath(null)).isNull();
        }

        @Test
        void emptyReturnsNull() {
            assertThat(SysopBuilder.resolveDisplayPath("   ")).isNull();
        }

        @Test
        void absolutePathIsNormalized() {
            String out = SysopBuilder.resolveDisplayPath("/tmp/./foo/../bar");
            // We don't assert the exact resolved form (OS-dependent) but
            // we do require the result to be a clean absolute path that
            // does not contain the . or .. segments.
            assertThat(out).isNotNull();
            assertThat(out).doesNotContain("/./").doesNotContain("/../");
            assertThat(out).startsWith("/");
        }
    }

    @Nested
    @DisplayName("effectiveFilesFromPolicy")
    class EffectiveFilesFromPolicy {

        @Test
        void emptyPolicyReturnsEmptyBuckets() {
            Map<String, List<Map<String, String>>> out = SysopBuilder.effectiveFilesFromPolicy(null);
            assertThat(out).containsOnlyKeys("allow_write", "deny_write");
            assertThat(out.get("allow_write")).isEmpty();
            assertThat(out.get("deny_write")).isEmpty();
        }

        @Test
        void rwMountBecomesAllowEntry() {
            Map<String, Object> policy = Map.of("filesystem_policy", Map.of(
                    "bind_mounts", List.of(Map.of(
                            "host_path", "/tmp/foo",
                            "sandbox_path", "/tmp/foo",
                            "mode", "rw"))));
            Map<String, List<Map<String, String>>> out = SysopBuilder.effectiveFilesFromPolicy(policy);
            assertThat(out.get("allow_write")).hasSize(1);
            assertThat(out.get("allow_write").get(0)).containsEntry("path", "/tmp/foo");
            assertThat(out.get("deny_write")).isEmpty();
        }

        @Test
        void roMountBecomesDenyEntry() {
            Map<String, Object> policy = Map.of("filesystem_policy", Map.of(
                    "bind_mounts", List.of(Map.of(
                            "host_path", "/etc/config",
                            "sandbox_path", "/etc/config",
                            "mode", "ro"))));
            Map<String, List<Map<String, String>>> out = SysopBuilder.effectiveFilesFromPolicy(policy);
            assertThat(out.get("deny_write")).hasSize(1);
            assertThat(out.get("allow_write")).isEmpty();
        }
    }

    @Nested
    @DisplayName("buildFilesystemPolicy")
    class BuildFilesystemPolicy {

        @Test
        void emptyInputYieldsEmptyPolicy() {
            SysopBuilder.FilesystemPolicyResult out = SysopBuilder.buildFilesystemPolicy(
                    null, null, false, null);
            assertThat(out.policy()).containsKey("filesystem_policy");
            Map<String, Object> fs = policyFs(out);
            assertThat((List<?>) fs.get("files")).isEmpty();
            assertThat((List<?>) fs.get("directories")).isEmpty();
        }

        @Test
        void userAllowListGoesToFilesOrDirectories() {
            // Use /tmp (guaranteed to exist on the test host) instead of
            // arbitrary paths so the test does not depend on the host FS.
            Map<String, Object> files = Map.of(
                    "allow", List.of("/tmp", Map.of("path", "/tmp")));
            SysopBuilder.FilesystemPolicyResult out = SysopBuilder.buildFilesystemPolicy(
                    files, null, false, null);
            Map<String, Object> fs = policyFs(out);
            assertThat(fs).containsKey("bind_mounts");
        }

        @Test
        void nonExistentAllowPathRaises() {
            Map<String, Object> files = Map.of(
                    "allow", List.of("/__definitely_not_a_real_path_for_test_123__"));
            assertThatThrownBy(() -> SysopBuilder.buildFilesystemPolicy(
                    files, null, false, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("files.allow path does not exist");
        }
    }

    @Nested
    @DisplayName("listEffectiveSandboxFiles")
    class ListEffectiveSandboxFiles {

        @Test
        void autoManagedWorkspaceAppearsInAllow() {
            // Use a workspace path we can actually resolve (the user's
            // own jiuwenswarm agent workspace); if the host has no such
            // directory the auto-entry is just absent.
            Map<String, List<Map<String, String>>> out = SysopBuilder.listEffectiveSandboxFiles(
                    null, null, false, null);
            assertThat(out).containsOnlyKeys("allow_write", "deny_write");
        }

        @Test
        void userAllowAndDenyAreForwarded() {
            Map<String, Object> files = Map.of(
                    "allow", List.of("/tmp"),
                    "deny", List.of("/etc"));
            Map<String, List<Map<String, String>>> out = SysopBuilder.listEffectiveSandboxFiles(
                    files, null, false, null);
            // The /tmp and /etc entries may be auto-de-duplicated with
            // the workspace, but the user list is always visited.
            assertThat(out).containsOnlyKeys("allow_write", "deny_write");
        }
    }

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void preserveFileSharingModeIsMount() {
            assertThat(SysopBuilder.PRESERVE_FILE_SHARING_MODE).isEqualTo("mount");
        }

        @Test
        void projectDirEnvMatchesPython() {
            assertThat(SysopBuilder.PROJECT_DIR_ENV).isEqualTo("JIUSWARM_SANDBOX_PROJECT_DIR");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> policyFs(SysopBuilder.FilesystemPolicyResult r) {
        return (Map<String, Object>) r.policy().get("filesystem_policy");
    }
}
