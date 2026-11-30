/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaAgentSkillStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DaSkillMaterializer 对账单测（L2 §7.4 DaSkillMaterializeSyncJob 承载）：
 * 正向追平（生效行物化 SKILL.md＋受管标记）、hub 行跳过自物化、反向
 * 移除（无生效行目录删、本地无标记目录不动——所有权判定）、registerHubInstall
 * 标记登记。<b>未测面如实声明</b>：skill_run 选择规则 SQL
 * （SOURCE_PRIORITY_CASE）在桩中不承载——桩按注入的生效行行事，SQL 回归
 * 归 PG 面（登记测试债务，不虚报）。同口径未测面：增量水位过滤（30s
 * 重叠窗与跨钟漏行——桩 findNamesUpdatedSince 忽略 mark 全名返回）；
 * 拍中 DB 异常时 pendingRetry 已清段的名悬置（guardedRound 保后续拍，
 * 该批重试名待行变更或重启追平——派生缓存陈旧，无持久丢失）；调度器侧
 * 水位推进策略（mark 仅轮成功后 CAS——失败拍不前进，覆 materializer 侧
 * 过滤语义之外）；hub 失势
 * WARN 的一过性假报边角（同名 stale manual 目录先于下载目录被扫到——
 * 下拍 mismatch-removal 自愈，观测面单拍噪声）；startup 变体 hub lost
 * WARN 锚串（正控制只锚 incremental 变体——对称面的启动路径零断言，
 * 锚串漂移不红）。
 *
 * @since 0.1.4
 */
public class DaSkillMaterializeSyncJobTest {
    private static final Instant NOW = Instant.parse("2026-10-18T00:00:00Z");

    /**
     * 正向追平：manual 生效行物化（SKILL.md 含 name/description/prompt＋
     * 受管标记 name\tsource）。
     *
     * @param root 技能安装根目录
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileAll_materializesEffectiveRows(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("research", "manual", "调研技能", "你是调研员"));
        DaSkillMaterializer materializer = new DaSkillMaterializer(root, store);
        DaSkillMaterializer.ReconcileReport report = materializer.reconcileAll();
        assertThat(report.rebuilt()).isEqualTo(1);
        assertThat(Files.readString(root.resolve("research/SKILL.md")))
                .contains("调研").contains("你是调研员");
        assertThat(Files.readString(root.resolve("research/.da-materialized")))
                .isEqualTo("research\tmanual");
        // DA 行 tools 是引用语义，front matter 不物化（core 注册
        // 面会把 tools 当自有工具注册，与宿主内建工具 id 冲突）
        assertThat(Files.readString(root.resolve("research/SKILL.md")))
                .doesNotContain("tools:");
    }

    /**
     * hub 行跳过自物化（内容承载者是 download 落盘）；registerHubInstall
     * 在真实目录写受管标记（反向对账所有权面）。
     *
     * @param root 技能安装根目录
     * @throws Exception 物化文件读写失败
     */
    @Test
    void hubRows_skipMaterialization_markerRegisters(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("hub-skill", "hub", "", ""));
        // 生效行口径：hub 行同样是生效行（真实 findEffectiveByName 含 hub）
        store.effective.put("hub-skill", row("hub-skill", "hub", "", ""));
        DaSkillMaterializer materializer = new DaSkillMaterializer(root, store);
        Path installDir = root.resolve("hub-skill");
        Files.createDirectories(installDir);
        Files.writeString(installDir.resolve("SKILL.md"), "download 落盘内容");
        materializer.registerHubInstall(installDir, "hub-skill");
        materializer.reconcileAll();
        // download 落盘内容不被行壳覆写；受管标记在场
        assertThat(Files.readString(installDir.resolve("SKILL.md")))
                .isEqualTo("download 落盘内容");
        assertThat(Files.readString(installDir.resolve(".da-materialized")))
                .isEqualTo("hub-skill\thub");
    }

    /**
     * 反向移除：受管目录无生效行（DA 直写 DELETE）被删；无标记的本地目录
     * （skill_create 产物）不动——所有权判定只认标记。
     *
     * @param root 技能安装根目录
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileRemoves_unownedDirectoriesUntouched(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("alive", "manual", "d", "p"));
        Path stale = root.resolve("stale");
        Files.createDirectories(stale);
        Files.writeString(stale.resolve(".da-materialized"), "已删除\tmanual");
        Path local = root.resolve("local-skill");
        Files.createDirectories(local);
        Files.writeString(local.resolve("SKILL.md"), "本地工具产物");
        DaSkillMaterializer.ReconcileReport report =
                new DaSkillMaterializer(root, store).reconcileAll();
        assertThat(report.removed()).isEqualTo(1);
        assertThat(stale).doesNotExist();
        assertThat(local).exists();
    }

    /**
     * 双源同名（manual＋hub 并存）：物化以 findEffectiveByName 生效行为准
     * （skill_run 口径——低优先级行不覆写高优先级物化）。
     *
     * @param root 技能安装根目录
     * @throws Exception 物化文件读写失败
     */
    @Test
    void sameName_effectiveRowWins(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("dual", "manual", "manual 描述", "manual 提示"));
        store.activeRows.add(row("dual", "hub", "hub 壳", ""));
        // 生效行桩：hub 优先（builtin > hub > plugin > manual）
        store.effective.put("dual", row("dual", "hub", "hub 壳", ""));
        Path installDir = root.resolve("dual");
        Files.createDirectories(installDir);
        Files.writeString(installDir.resolve("SKILL.md"), "download 内容");
        new DaSkillMaterializer(root, store).reconcileAll();
        assertThat(Files.readString(installDir.resolve("SKILL.md")))
                .isEqualTo("download 内容");
    }

    /**
     * 增量对账：变更名集重解析生效行；未变更不写盘（mtime 稳定——
     * 消费面 core SkillManager 按文件 mtime 增量刷新）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileSince_changedNameOnly_rematerializes(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("inc-skill", "manual", "v1 描述", "v1 提示"));
        store.allRows.add(row("inc-skill", "manual", "v1 描述", "v1 提示"));
        new DaSkillMaterializer(root, store).reconcileAll();
        Path file = root.resolve("inc-skill/SKILL.md");
        long firstMtime = java.nio.file.Files.getLastModifiedTime(file).toMillis();
        // 未变更：mtime 不动（内容相等短路）
        new DaSkillMaterializer(root, store).reconcileSince(java.time.Instant.now());
        assertThat(java.nio.file.Files.getLastModifiedTime(file).toMillis()).isEqualTo(firstMtime);
        // 变更：描述更新后增量拍重物化
        store.activeRows.clear();
        store.allRows.clear();
        store.activeRows.add(row("inc-skill", "manual", "v2 描述", "v1 提示"));
        store.allRows.add(row("inc-skill", "manual", "v2 描述", "v1 提示"));
        new DaSkillMaterializer(root, store).reconcileSince(java.time.Instant.now());
        assertThat(java.nio.file.Files.readString(file)).contains("v2 描述");
    }

    /**
     * hub 生效且安装目录名与行名独立时，扫描必须由内容驱动命中：
     * 健康 hub 不得出现 lost WARN，下载目录与标记保持原样。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void hubEffectiveWithAliasedDirName_noFalseWarnNoOverwrite(@TempDir Path root) throws Exception {
        ch.qos.logback.classic.Logger materializerLog = logbackLogger(DaSkillMaterializer.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        materializerLog.addAppender(appender);
        ch.qos.logback.classic.Level priorLevel = materializerLog.getLevel();
        materializerLog.setLevel(ch.qos.logback.classic.Level.INFO);
        try {
            // 管线活性正控制：先触发已知事件（stale 受管目录移除 INFO＋hub
            // 失势 WARN）——INFO 证捕获管线活、WARN 证缺席断言的锚串有效
            // （措辞漂移时正控制先红，不静默空真）
            staleDirRemovalScenario(root);
            hubLostDirScenario(root);
            hubAliasedDirScenario(root);
        } finally {
            materializerLog.setLevel(priorLevel);
            materializerLog.detachAppender(appender);
        }
        // 活性证明：正控制事件确被捕获（管线活着——缺席断言才有意义）
        assertThat(appender.list.stream()
                .anyMatch(event -> event.getFormattedMessage()
                        .contains("stale managed skill dir removed"))).isTrue();
        // WARN 锚证明：hub 失势正控制确被捕获（锚串有效——措辞漂移先红在此）
        assertThat(appender.list.stream()
                .anyMatch(event -> event.getFormattedMessage()
                        .contains("hub skill download dir lost"))).isTrue();
        // 判别力断言（限定作用域到 agent.v2）：健康 hub 不得出现 lost 误报
        // （路径直查回退形态此 WARN 必触发——本断言防回退）
        assertThat(appender.list.stream()
                .filter(event -> event.getFormattedMessage().contains("hub skill download dir lost")
                        && event.getFormattedMessage().contains("agent.v2")))
                .isEmpty();
    }

    /**
     * 主场景：hub 生效＋安装目录名与行名独立——扫式内容驱动命中（无 lost
     * WARN、下载目录与标记原样存活）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    private void hubAliasedDirScenario(Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("agent.v2", "hub", "hub 壳", ""));
        store.allRows.add(row("agent.v2", "hub", "hub 壳", ""));
        store.effective.put("agent.v2", row("agent.v2", "hub", "hub 壳", ""));
        // hub 安装目录名与行名独立（dir≠行名——裸名/safeName 两种直查回退
        // 变体均 miss，扫式内容驱动均命中——双防）
        Path installDir = root.resolve("agent-v2-pkg");
        java.nio.file.Files.createDirectories(installDir);
        java.nio.file.Files.writeString(installDir.resolve("SKILL.md"), "download 内容");
        java.nio.file.Files.writeString(installDir.resolve(".da-materialized"), "agent.v2\thub");
        new DaSkillMaterializer(root, store).reconcileSince(java.time.Instant.now());
        // 扫式按内容命中：异名目录不被覆写、不被移除（健康 hub 原样）
        assertThat(java.nio.file.Files.readString(installDir.resolve("SKILL.md")))
                .isEqualTo("download 内容");
        assertThat(java.nio.file.Files.readString(installDir.resolve(".da-materialized")))
                .isEqualTo("agent.v2\thub");
        assertThat(installDir).exists();
    }

    /**
     * marker 缺失但 SKILL.md 内容相等时，不得因内容相等提前返回，
     * 必须完整重写并补回 marker。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void markerMissing_rematerializedDespiteContentEqual(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("half-skill", "manual", "描述", "提示"));
        store.allRows.add(row("half-skill", "manual", "描述", "提示"));
        new DaSkillMaterializer(root, store).reconcileAll();
        Path dir = root.resolve("half-skill");
        // 制造半态：删 marker、保 SKILL.md
        java.nio.file.Files.delete(dir.resolve(".da-materialized"));
        new DaSkillMaterializer(root, store).reconcileSince(java.time.Instant.now());
        // 内容相等也必须整写补回 marker（早退条件两文件同检）
        assertThat(java.nio.file.Files.readString(dir.resolve(".da-materialized")))
                .isEqualTo("half-skill\tmanual");
    }

    /**
     * 高优行停用后，其名称仍进入变更集；生效行切换到低优 manual 行时，
     * 同名目录原地接管并更新 marker 来源。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileSince_highPriorityDeactivated_switchTracked(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        // hub 行（原生效）＋manual 行（失势中）——hub 的 updated_at 更新触发 deactivate
        store.allRows.add(row("switch-skill", "manual", "manual 描述", "manual 提示"));
        store.allRows.add(row("switch-skill", "hub", "hub 壳", ""));
        store.effective.put("switch-skill", row("switch-skill", "hub", "hub 壳", ""));
        Path installDir = root.resolve("switch-skill");
        java.nio.file.Files.createDirectories(installDir);
        java.nio.file.Files.writeString(installDir.resolve("SKILL.md"), "download 内容");
        java.nio.file.Files.writeString(installDir.resolve(".da-materialized"), "switch-skill\thub");
        // deactivate 后 manual 生效
        store.effective.put("switch-skill", row("switch-skill", "manual", "manual 描述", "manual 提示"));
        new DaSkillMaterializer(root, store).reconcileSince(java.time.Instant.now());
        // manual 生效行接管目录（同名）——SKILL.md 反映 manual、marker 切 source
        assertThat(java.nio.file.Files.readString(installDir.resolve("SKILL.md")))
                .contains("manual 提示");
        assertThat(java.nio.file.Files.readString(installDir.resolve(".da-materialized")))
                .isEqualTo("switch-skill\tmanual");
    }

    /**
     * 10-22 实测 SK-01/SK-12：中文名行的目录名照旧安全化，头部 name 写原名；按目录名登记后改用原名登记，
     * hub 安装目录（标记来源 hub）与只含 ASCII 的名字不动。
     *
     * @param root 技能安装根目录
     * @throws Exception 物化文件读写失败
     */
    @Test
    void chineseRowRegistersUnderOriginalName(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("深度检索", "builtin", "三层递进检索", "按 L0/L1/L2 检索"));
        store.activeRows.add(row("research", "manual", "调研技能", "你是调研员"));
        new DaSkillMaterializer(root, store).reconcileAll();
        Path hubDir = root.resolve("hub-skill");
        Files.createDirectories(hubDir);
        Files.writeString(hubDir.resolve("SKILL.md"), "---\nname: Hub Skill\ndescription: from hub\n---\nbody");
        Files.writeString(hubDir.resolve(".da-materialized"), "hub-skill\thub");
        String dirName = DaSkillMaterializer.safeName("深度检索");
        com.openjiuwen.core.singleagent.skills.SkillManager manager =
                new com.openjiuwen.core.singleagent.skills.SkillManager("da-materializer-test",
                        ignored -> new com.openjiuwen.core.sysop.local.LocalFsOperation(null));
        manager.register(root);

        int adopted = DaSkillMaterializer.adoptOriginalNames(manager);

        assertThat(dirName).startsWith("____-");
        assertThat(Files.readString(root.resolve(dirName + "/SKILL.md"))).contains("name: \"深度检索\"");
        assertThat(Files.readString(root.resolve("research/SKILL.md"))).as("ASCII 名字的内容不变")
                .contains("name: research\n");
        assertThat(adopted).isEqualTo(1);
        assertThat(manager.getNames()).containsExactlyInAnyOrder("深度检索", "research", "hub-skill");
        assertThat(manager.get("深度检索").getDirectory().getFileName().toString()).isEqualTo(dirName);
    }

    /**
     * 按名对账只物化给定名，未点名行不动。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileNames_materializesOnlyGivenNames(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("named-a", "manual", "a 描述", "a 提示"));
        store.activeRows.add(row("named-b", "manual", "b 描述", "b 提示"));
        DaSkillMaterializer.ReconcileReport report =
                new DaSkillMaterializer(root, store).reconcileNames(List.of("named-a"));
        assertThat(report.rebuilt()).isEqualTo(1);
        assertThat(report.removed()).isZero();
        assertThat(Files.readString(root.resolve("named-a/SKILL.md"))).contains("a 提示");
        assertThat(root.resolve("named-b")).doesNotExist();
    }

    /**
     * 生效行不存在时移除该名受管目录（本地无标记目录不动）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileNames_removesManagedDirWithoutEffectiveRow(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        Path gone = root.resolve("gone");
        Files.createDirectories(gone);
        Files.writeString(gone.resolve(".da-materialized"), "gone\tmanual");
        Path local = root.resolve("local-tool");
        Files.createDirectories(local);
        Files.writeString(local.resolve("SKILL.md"), "本地工具产物");
        DaSkillMaterializer.ReconcileReport report =
                new DaSkillMaterializer(root, store).reconcileNames(List.of("gone"));
        assertThat(report.removed()).isEqualTo(1);
        assertThat(gone).doesNotExist();
        assertThat(local).exists();
    }

    /**
     * hub 生效行不覆写下载目录（内容承载者是 download 落盘）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileNames_hubEffectiveKeepsDownloadDir(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.effective.put("hubs", row("hubs", "hub", "", ""));
        Path installDir = root.resolve("hubs");
        Files.createDirectories(installDir);
        Files.writeString(installDir.resolve("SKILL.md"), "download 内容");
        Files.writeString(installDir.resolve(".da-materialized"), "hubs\thub");
        DaSkillMaterializer materializer = new DaSkillMaterializer(root, store);
        DaSkillMaterializer.ReconcileReport report = materializer.reconcileNames(List.of("hubs"));
        assertThat(report.rebuilt()).isZero();
        assertThat(report.removed()).isZero();
        assertThat(Files.readString(installDir.resolve("SKILL.md"))).isEqualTo("download 内容");
    }

    /**
     * 失势源目录先移除再按生效行物化（hub 残留被 manual 生效行接管）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileNames_supersededSourceRemovedThenMaterialized(@TempDir Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("switch", "manual", "manual 描述", "manual 提示"));
        Path dir = root.resolve("switch");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), "download 内容");
        Files.writeString(dir.resolve(".da-materialized"), "switch\thub");
        DaSkillMaterializer.ReconcileReport report =
                new DaSkillMaterializer(root, store).reconcileNames(List.of("switch"));
        assertThat(report.removed()).isEqualTo(1);
        assertThat(report.rebuilt()).isEqualTo(1);
        assertThat(Files.readString(dir.resolve("SKILL.md"))).contains("manual 提示");
        assertThat(Files.readString(dir.resolve(".da-materialized"))).isEqualTo("switch\tmanual");
    }

    private static DaAgentSkillStore.SkillRow row(final String name, final String source,
            final String description, final String prompt) {
        return new DaAgentSkillStore.SkillRow("id-" + name + "-" + source, name, source,
                description, prompt, new String[0], "main", true, "default-user",
                null, null, new String[0], NOW);
    }

    /**
     * 技能仓储桩（活跃行＋生效行口径）。
     */
    private static final class StubSkillStore extends DaAgentSkillStore {
        private final List<SkillRow> activeRows = new ArrayList<>();

        private final List<SkillRow> allRows = new ArrayList<>();

        private final Map<String, SkillRow> effective = new ConcurrentHashMap<>();

        private StubSkillStore() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }

        @Override
        public List<SkillRow> findAllActive() {
            return List.copyOf(activeRows);
        }

        @Override
        public java.util.Set<String> findNamesUpdatedSince(final java.time.Instant mark) {
            // 生产语义：包含停用行名；deactivate 会更新 updated_at，生效行切换依赖该变更集合，
            // hub 名称同样进入集合，保证来源切换可被追踪。
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            for (SkillRow row : allRows) {
                names.add(row.name());
            }
            return names;
        }

        @Override
        public Optional<SkillRow> findEffectiveByName(final String name) {
            if (effective.containsKey(name)) {
                return Optional.of(effective.get(name));
            }
            return activeRows.stream()
                    .filter(row -> row.name().equals(name) && !"hub".equals(row.source()))
                    .findFirst();
        }
    }

    /**
     * WARN 正控制场景：hub 生效行＋无受管目录→lost WARN（证明缺席断言
     * 的 WARN 锚串有效——措辞漂移时此正控制先红）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    private void hubLostDirScenario(Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        store.activeRows.add(row("lost-hub", "hub", "hub 壳", ""));
        store.allRows.add(row("lost-hub", "hub", "hub 壳", ""));
        store.effective.put("lost-hub", row("lost-hub", "hub", "hub 壳", ""));
        new DaSkillMaterializer(root, store).reconcileSince(java.time.Instant.now());
    }

    /**
     * 活性正控制场景：受管目录无生效行→移除 INFO（已知事件——证明捕获
     * 管线活着，缺席断言背靠活性证明）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    private void staleDirRemovalScenario(Path root) throws Exception {
        StubSkillStore store = new StubSkillStore();
        Path stale = root.resolve("stale-skill");
        java.nio.file.Files.createDirectories(stale);
        java.nio.file.Files.writeString(stale.resolve(".da-materialized"), "stale-skill\tmanual");
        new DaSkillMaterializer(root, store).reconcileAll();
    }

    /**
     * 取 logback 具体 Logger（instanceof 守卫零 cast——SseBridgeTest 先例形态）。
     *
     * @param slf4jName 日志名类
     * @return logback Logger
     */
    private static ch.qos.logback.classic.Logger logbackLogger(final Class<?> slf4jName) {
        org.slf4j.Logger slf4j = org.slf4j.LoggerFactory.getLogger(slf4jName);
        if (slf4j instanceof ch.qos.logback.classic.Logger logback) {
            return logback;
        }
        throw new AssertionError("logback binding expected but got: " + slf4j.getClass());
    }
}
