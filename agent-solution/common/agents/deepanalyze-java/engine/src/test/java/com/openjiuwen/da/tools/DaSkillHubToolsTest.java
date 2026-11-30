/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 技能中心两件行为测试——检索/上限、降级可区分错误、安装的身份交接与失败面。
 */
class DaSkillHubToolsTest {
    @TempDir
    Path tempDir;

    private SkillManager manager;

    private FakeHub hub;

    private Path skillsRoot;

    /**
     * 工具 invoke 返回值转 ToolOutput 信封（类型不符抛 AssertionError）。
     *
     * @param raw 工具 invoke 返回值
     * @return ToolOutput 信封（类型不符抛 AssertionError）
     */
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    /**
     * 取 data 为 Map（先检查实际类型）。
     *
     * @param result 工具信封
     * @return data Map（类型不符抛 AssertionError）
     */
    private static Map<?, ?> dataMap(final ToolOutput result) {
        if (result.getData() instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map data but was: "
                + (result.getData() == null ? "null" : result.getData().getClass()));
    }

    /**
     * 取键值为布尔（先检查实际类型）。
     *
     * @param data data Map
     * @param key 键名
     * @return 布尔值（类型不符抛 AssertionError）
     */
    private static boolean dataBool(final Map<?, ?> data, final String key) {
        if (data.get(key) instanceof Boolean value) {
            return value;
        }
        throw new AssertionError("expected boolean for " + key + " but was: " + data.get(key));
    }

    /**
     * 取键值为列表（先检查实际类型）。
     *
     * @param data data Map
     * @param key 键名
     * @return 列表（类型不符抛 AssertionError）
     */
    private static List<?> dataListKey(final Map<?, ?> data, final String key) {
        if (data.get(key) instanceof List<?> list) {
            return list;
        }
        throw new AssertionError("expected list for " + key + " but was: " + data.get(key));
    }

    /**
     * 取列表元素为 Map（先检查实际类型）。
     *
     * @param list 列表
     * @param index 下标
     * @return 元素 Map（类型不符抛 AssertionError）
     */
    private static Map<?, ?> listMapAt(final List<?> list, final int index) {
        if (list.get(index) instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map at " + index + " but was: " + list.get(index));
    }

    /**
     * 取键值（先检查实际类型；用于断言 null 的场景）。
     *
     * @param data data Map
     * @param key 键名
     * @return 键值（可能为 null）
     */
    private static Object dataValue(final Map<?, ?> data, final String key) {
        return data.get(key);
    }

    /**
     * 准备注册表与桩访问面。
     */
    @BeforeEach
    void setUp() {
        manager = new SkillManager("da-skillhub-test", ignored -> new LocalFsOperation(null));
        hub = new FakeHub(tempDir);
        skillsRoot = tempDir.resolve("skills");
    }

    @Test
    void searchReturnsResultsWithHint() {
        DaSkillHubTools.SkillHubSearchTool tool = new DaSkillHubTools.SkillHubSearchTool(hub);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("query", "检索"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat((dataMap(result)).get("total")).isEqualTo(2);
        assertThat(String.valueOf((dataMap(result)).get("hint"))).contains("install");
        List<?> skills = dataListKey(dataMap(result), "skills");
        assertThat(listMapAt(skills, 0).get("version")).isEqualTo("1.2.0");
    }

    @Test
    void searchRequiresQuery() {
        DaSkillHubTools.SkillHubSearchTool tool = new DaSkillHubTools.SkillHubSearchTool(hub);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("query is required");
    }

    @Test
    void searchHonorsLimit() {
        DaSkillHubTools.SkillHubSearchTool tool = new DaSkillHubTools.SkillHubSearchTool(hub);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("query", "检索", "limit", 1), Map.of()));

        assertThat((dataMap(result)).get("total")).isEqualTo(1);
    }

    @Test
    void searchDegradesDistinguishablyWhenHubAbsent() {
        DaSkillHubTools.SkillHubSearchTool tool = new DaSkillHubTools.SkillHubSearchTool(null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("query", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("degraded").contains("skill_search");
    }

    @Test
    void searchNetworkFailureCarriesHint() {
        hub.failSearch = true;
        DaSkillHubTools.SkillHubSearchTool tool = new DaSkillHubTools.SkillHubSearchTool(hub);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("query", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("search failed").contains("network");
    }

    @Test
    void installRegistersAndBridgesIdentity() throws IOException {
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                        hub, manager, skillsRoot, null, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("skillId", "deep-research"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("skillId")).isEqualTo("deep-research");
        assertThat(String.valueOf(data.get("localName"))).isEqualTo("deep-research");
        assertThat(manager.has("deep-research")).isTrue();
        assertThat(String.valueOf(data.get("path"))).as("资产落 skillsRoot（单一物理锚）")
                .startsWith(skillsRoot.toString());
        assertThat(Files.exists(skillsRoot.resolve("deep-research").resolve("SKILL.md"))).isTrue();
    }

    @Test
    void installTwiceSecondRefusedWithHint() throws IOException {
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                        hub, manager, skillsRoot, null, null);
        asToolOutput(tool.invoke(Map.of("skillId", "quick-scan"), Map.of()));

        ToolOutput second = asToolOutput(tool.invoke(Map.of("skillId", "quick-scan"), Map.of()));

        assertThat(second.isSuccess()).isFalse();
        assertThat(second.getError()).contains("already installed").contains("skill_delete");
    }

    @Test
    void installThenSkillDeleteRemovesDisk() throws IOException {
        DaSkillHubTools.SkillHubInstallTool installer =
                new DaSkillHubTools.SkillHubInstallTool(
                        hub, manager, skillsRoot, null, null);
        asToolOutput(installer.invoke(Map.of("skillId", "quick-scan"), Map.of()));
        DaSkillTools.SkillDeleteTool deleter = new DaSkillTools.SkillDeleteTool(manager, skillsRoot, null);

        ToolOutput deleted = asToolOutput(deleter.invoke(Map.of("name", "quick-scan"), Map.of()));

        assertThat(deleted.isSuccess()).isTrue();
        assertThat(dataBool(dataMap(deleted), "directoryRemoved"))
                .as("skillsRoot 内的安装件可删盘").isTrue();
        assertThat(Files.exists(skillsRoot.resolve("quick-scan"))).isFalse();
    }

    @Test
    void installAcceptsSlugAlias() throws IOException {
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                        hub, manager, skillsRoot, null, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("slug", "quick-scan"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(manager.has("quick-scan")).isTrue();
    }

    @Test
    void installUnknownIdReportsFailureWithHint() {
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                        hub, manager, skillsRoot, null, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("skillId", "ghost"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("install failed").contains("network");
    }

    @Test
    void installRequiresSkillId() {
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                        hub, manager, skillsRoot, null, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("skillId is required");
    }

    @Test
    void installDegradesDistinguishablyWhenHubAbsent() {
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                null, manager, skillsRoot, null, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("skillId", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("degraded").contains("skill_search");
    }

    @Test
    void installByUniqueSkillNameResolvesToHubId() throws IOException {
        hub.notFoundIds.add("pdf-structured-extract");
        hub.searchHits = List.of(new SkillHubSearchResult("0cc8", "pdf-structured-extract", "1.0.0", "PDF"),
                new SkillHubSearchResult("77aa", "pdf-nl-edit", "1.0.0", "PDF edit"));
        hub.idNames.put("0cc8", "pdf-structured-extract");

        ToolOutput result = install("pdf-structured-extract");

        assertThat(result.isSuccess()).as(String.valueOf(result.getError())).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("skillId")).isEqualTo("0cc8");
        assertThat(data.get("resolvedFromName")).isEqualTo("pdf-structured-extract");
        assertThat(data.get("localName")).isEqualTo("pdf-structured-extract");
        assertThat(manager.has("pdf-structured-extract")).isTrue();
        assertThat(Files.exists(skillsRoot.resolve("pdf-structured-extract").resolve("SKILL.md"))).isTrue();
    }

    // 检索 / 安装失败：报错里带着原因与下一步怎么做，技能没有装上
    @ParameterizedTest(name = "{0}")
    @MethodSource("failedHubCalls")
    void failedCallNamesCauseAndNextStep(Function<DaSkillHubToolsTest, ToolOutput> call, String target,
            List<String> hints) {
        ToolOutput result = call.apply(this);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains(hints);
        assertThat(manager.has(target)).isFalse();
    }

    static Stream<Arguments> failedHubCalls() {
        return Stream.of(
                failure("技能中心未配置：报出缺的配置项", test -> search(null), "x", "not configured", "SKILLHUB_ENDPOINT"),
                failure("同名技能有多个：列出候选 id", test -> {
                    test.hub.notFoundIds.add("dup-skill");
                    test.hub.searchHits = List.of(new SkillHubSearchResult("id-1", "dup-skill", "1", "a"),
                            new SkillHubSearchResult("id-2", "dup-skill", "1", "b"));
                    return test.install("dup-skill");
                }, "dup-skill", "id-1", "id-2"),
                failure("按名字也找不到：保留 NOT_FOUND 与检索提示", test -> {
                    test.hub.notFoundIds.add("nothing-like-this");
                    return test.install("nothing-like-this");
                }, "nothing-like-this", "NOT_FOUND", "skill_hub_search"),
                failure("鉴权失败：提示检查令牌", test -> {
                    test.hub.searchFailure = new SkillHubException(SkillHubErrorCategory.AUTH_FAILED, "status=401");
                    return search(test.hub);
                }, "x", "AUTH_FAILED", "SKILLHUB_TOKEN"),
                failure("下载失败：保留原因与重试提示", test -> {
                    test.hub.downloadFailure = new SkillHubException(SkillHubErrorCategory.DOWNLOAD_FAILED,
                            "download io error host=obs.example.com "
                                    + "cause=HttpConnectTimeoutException: HTTP connect timed out");
                    return test.install("quick-scan");
                }, "quick-scan", "DOWNLOAD_FAILED", "HttpConnectTimeoutException", "host=obs.example.com",
                        "retry later"));
    }

    @Test
    void installWritesSkillDescriptionToStore() {
        RecordingSkillStore store = new RecordingSkillStore();
        DaSkillHubTools.SkillHubInstallTool tool = new DaSkillHubTools.SkillHubInstallTool(
                hub, manager, skillsRoot, store, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("skillId", "quick-scan"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(store.rows).containsExactly("quick-scan|来自技能中心的技能");
    }

    private static Arguments failure(String why, Function<DaSkillHubToolsTest, ToolOutput> call, String target,
            String... hints) {
        return Arguments.of(Named.of(why, call), target, List.of(hints));
    }

    private static ToolOutput search(SkillHubRuntimeProvider provider) {
        return asToolOutput(new DaSkillHubTools.SkillHubSearchTool(provider).invoke(Map.of("query", "x"), Map.of()));
    }

    private ToolOutput install(String skillId) {
        return asToolOutput(installer().invoke(Map.of("skillId", skillId), Map.of()));
    }

    private DaSkillHubTools.SkillHubInstallTool installer() {
        return new DaSkillHubTools.SkillHubInstallTool(hub, manager, skillsRoot, null, null);
    }

    /**
     * 记录 Hub 安装直写参数的技能仓储桩（不连库）。
     */
    private static final class RecordingSkillStore extends com.openjiuwen.da.ownstore.DaAgentSkillStore {
        private final List<String> rows = new java.util.ArrayList<>();

        private RecordingSkillStore() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }

        @Override
        public void upsertOnHubInstall(final String name, final String description, final String prompt,
                final String tenantId) {
            rows.add(name + "|" + description);
        }
    }

    /**
     * 桩访问面：检索返回固定两条；下载按 id 落一个最小技能目录并返回路径。
     */
    private static final class FakeHub implements SkillHubRuntimeProvider {
        private final Path root;

        private final java.util.Set<String> notFoundIds = new java.util.HashSet<>();

        private final Map<String, String> idNames = new java.util.HashMap<>();

        private List<SkillHubSearchResult> searchHits = List.of(
                new SkillHubSearchResult("deep-research", "deep-research", "1.2.0", "深度调研技能"),
                new SkillHubSearchResult("quick-scan", "quick-scan", "0.9.1", "快速扫描技能"));

        private SkillHubException searchFailure;

        private SkillHubException downloadFailure;

        private boolean failSearch;

        private FakeHub(final Path root) {
            this.root = root;
        }

        /**
         * 检索技能中心。
         *
         * @param keyword 关键词
         * @return 命中技能
         */
        @Override
        public List<SkillHubSearchResult> search(final String keyword) {
            if (failSearch) {
                throw new IllegalStateException("connection refused");
            }
            if (searchFailure != null) {
                throw searchFailure;
            }
            return searchHits;
        }

        /**
         * 启动桩（测试桩无需生命周期）。
         *
         * @param config 技能中心配置（桩不消费）
         * @param token 访问令牌（桩不消费）
         */
        @Override
        public void start(final com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig config,
                final String token) {
            // 测试桩无需生命周期
        }

        @Override
        public boolean download(final com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig config,
                final String skillId) {
            return true;
        }

        @Override
        public boolean verify(final Path skillPath) {
            return true;
        }

        @Override
        public void stop() {
            // 测试桩无需生命周期
        }

        @Override
        public Path download(final String skillId) {
            if ("ghost".equals(skillId)) {
                throw new IllegalStateException("not found on hub");
            }
            if (downloadFailure != null) {
                throw downloadFailure;
            }
            if (notFoundIds.contains(skillId)) {
                throw new SkillHubException(SkillHubErrorCategory.NOT_FOUND, "status=404");
            }
            String name = idNames.getOrDefault(skillId, skillId);
            Path dir = idNames.containsKey(skillId) ? root.resolve(skillId).resolve(name) : root.resolve(skillId);
            try {
                Files.createDirectories(dir);
                Files.writeString(dir.resolve("SKILL.md"),
                        "---\nname: " + name + "\ndescription: 来自技能中心的技能\n---\n\n按技能指令执行。",
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
            return dir;
        }
    }
}
