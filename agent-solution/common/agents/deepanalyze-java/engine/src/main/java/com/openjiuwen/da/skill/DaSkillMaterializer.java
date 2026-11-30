/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.skill;

import com.openjiuwen.core.singleagent.skills.Skill;
import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.da.ownstore.DaAgentSkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 技能物化器（FEAT-069 §3.5/§4.6）——agent_skills 生效行 → 物化磁盘
 * 目录（SKILL.md）——「物化即生效」：DaAgentFactory 每任务扫描
 * local-fallback-dir 注册，物化目录在与不在直接决定可激活集合。
 *
 * <p>生效行按 skill_run 口径解析（DaAgentSkillStore.findEffectiveByName）
 * ——同 name 多 source 并存时按 builtin &gt; hub &gt; plugin &gt; manual。
 * 目录名限字符集 [a-zA-Z0-9_-]（越界字符替换为下划线并附短哈希）；front matter name 写行原名
 * （中文名照原样，加引号），技能按原名登记见 {@link #adoptOriginalNames}。</p>
 *
 * @since 0.1.4
 */
public class DaSkillMaterializer {
    /** 受管标记文件名（内容＝行名\t来源）。 */
    private static final String MANAGED_MARKER = ".da-materialized";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaSkillMaterializer.class);

    private final Path materializeRoot;

    private final DaAgentSkillStore skillStore;

    /**
     * 物化失败待重试名集（瞬时故障恢复后追平——增量化后每拍全量自愈已移除）。
     */
    private final java.util.Set<String> pendingRetry = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 启动全量对账开始时刻（调度器 mark 初值——消除 bean 创建与调度间漏行窗）。
     */
    private final java.time.Instant startupMark = java.time.Instant.now();

    /**
     * 构造物化器。
     *
     * @param materializeRoot 物化根目录（= skills local-fallback-dir）
     * @param skillStore 技能仓储
     */
    public DaSkillMaterializer(final Path materializeRoot, final DaAgentSkillStore skillStore) {
        this.materializeRoot = materializeRoot;
        this.skillStore = skillStore;
    }

    /**
     * 对账报告。
     *
     * @param rebuilt 重建目录数
     * @param removed 移除目录数
     */
    public record ReconcileReport(int rebuilt, int removed) {
    }

    /**
     * 启动全量对账开始时刻（调度器增量水位初值——材料化器构造时锚定，
     * 消除 bean 创建与调度器 mark 间的毫秒漏行窗）。
     *
     * @return 对账开始前时刻
     */
    public java.time.Instant startupMark() {
        return startupMark;
    }

    /**
     * 全量对账（启动期）：按 DB 生效集合重建物化——应生效 name 重建目录、
     * 无生效行的目录移除（覆盖 DA 直写 DELETE 的删除盲区）。只追平不
     * 反转：以 DB 行按选择规则计算出的应生效集为唯一权威。
     *
     * @return 对账报告（重建数/移除数）
     */
    public synchronized ReconcileReport reconcileAll() {
        // 按名去重、以 findEffectiveByName 返回的生效行为内容源（skill_run 口径
        // §5.4——低优先级行绝不覆写高优先级物化；hub 行的 download 富体由 hub 分支
        // 的跳过守卫保护（reconcileAll/reconcileSince 内联））
        java.util.Set<String> seenNames = new java.util.LinkedHashSet<>();
        for (DaAgentSkillStore.SkillRow row : skillStore.findAllActive()) {
            seenNames.add(row.name());
        }
        int rebuilt = 0;
        for (String name : seenNames) {
            java.util.Optional<DaAgentSkillStore.SkillRow> effective =
                    skillStore.findEffectiveByName(name);
            if (effective.isEmpty()) {
                continue;
            }
            DaAgentSkillStore.SkillRow row = effective.get();
            if ("hub".equals(row.source())) {
                if (!hasManagedDirFor(name) || !isHubDirSource(name)) {
                    // 与 reconcileSince 同判据（可观测对称——两路径同终态同留痕）
                    LOGGER.warn("hub skill download dir lost in startup pass: {} "
                            + "(dir missing or superseded; reinstall via skill_hub_install)", name);
                }
                continue;
            }
            if (materializeIfChanged(row)) {
                rebuilt++;
            }
            // 失败名（pendingRetry）不计 rebuilt——重建数只计真实落盘（诚实
            // 计数；失败经 ERROR 日志＋pendingRetry 追平面可见）
        }
        int removed = removeDirectoriesWithoutEffectiveRow();
        return new ReconcileReport(rebuilt, removed);
    }

    /**
     * 增量追平（周期对账）：updated 行中生效者重建物化＋反向核对（受管
     * 目录中无生效行者移除——L2 §3.5 双向追平；DA 直写 DELETE 的删除
     * 面在周期节拍兑现，不必等重启）。
     *
     * @param mark 上次对账时刻
     * @return 重建数
     */
    public synchronized int reconcileSince(final java.time.Instant mark) {
        // 增量面（碰撞细则）：安全重叠窗 30s 防跨钟漏行（重处理幂等无害）；
        // 变更**名集**逐名重解析生效行（不直接物化变更行——生效行可能切换
        // 到旧 updated_at 的低优行）；反向核对照旧每拍（DA DELETE 无
        // updated_at 对水位不可见）
        java.time.Instant watermark = mark.minusSeconds(30L);
        java.util.Set<String> names = new java.util.LinkedHashSet<>(
                skillStore.findNamesUpdatedSince(watermark));
        names.addAll(pendingRetry);
        pendingRetry.clear();
        int rebuilt = 0;
        for (String name : names) {
            java.util.Optional<DaAgentSkillStore.SkillRow> effective =
                    skillStore.findEffectiveByName(name);
            if (effective.isEmpty()) {
                continue;
            }
            DaAgentSkillStore.SkillRow row = effective.get();
            if ("hub".equals(row.source())) {
                // hub 失去生效性（高优行 deactivate 后切到本行前的 hub 时期）
                // ——可观测留痕（对照 reconcileAll 的 WARN 面）：下载目录已
                // /将被 mismatch-removal 移除，重新激活需重装（无自动重下载）
                if (!hasManagedDirFor(name) || !isHubDirSource(name)) {
                    LOGGER.warn("hub skill download dir lost in incremental pass: {} "
                            + "(dir superseded/removed while hub row effective; "
                            + "reinstall via skill_hub_install to restore)", name);
                }
                continue;
            }
            if (materializeIfChanged(row)) {
                rebuilt++;
            }
        }
        removeDirectoriesWithoutEffectiveRow();
        return rebuilt;
    }

    /**
     * 按名即时对账（远程触发）：对给定技能名逐名解析生效行——生效行存在则物化
     * 或更新，不存在则移除该名受管目录。与启动全量、周期增量共用物化器实例锁
     * 串行化，避免并发写物化目录；名集为空时不动作（全量由 {@link #reconcileAll}
     * 承担，调用方按需判空）。
     *
     * <p>受管目录索引一次性建立（名→目录），逐名判定不再全目录重扫——名集规模
     * 对锁持有时间的影响降为 O(名数+目录数)。判据与 {@link #reconcileSince} 同源：
     * 先移除同名失势残留（标记 source 与生效行 source 不符），再按生效行物化；
     * hub 生效行只留痕不覆写（内容承载者是 download 落盘目录）。</p>
     *
     * @param names 技能名集（null/空返回零报告）
     * @return 对账报告（重建数/移除数）
     */
    public synchronized ReconcileReport reconcileNames(final java.util.Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return new ReconcileReport(0, 0);
        }
        java.util.Map<String, java.util.List<ManagedDir>> index = indexManagedDirs();
        int rebuilt = 0;
        int removed = 0;
        for (String name : new java.util.LinkedHashSet<>(names)) {
            if (name == null || name.isBlank()) {
                continue;
            }
            java.util.List<ManagedDir> dirs = index.getOrDefault(name, java.util.List.of());
            java.util.Optional<DaAgentSkillStore.SkillRow> effective =
                    skillStore.findEffectiveByName(name);
            if (effective.isEmpty()) {
                removed += removeManagedDirs(dirs, name, null);
                continue;
            }
            DaAgentSkillStore.SkillRow row = effective.get();
            // 失势残留先移除（与全量/周期面同判据），再按生效行物化
            removed += removeManagedDirs(dirs, name, row.source());
            if ("hub".equals(row.source())) {
                // hub 内容承载者是 download 落盘目录，不覆写；目录丢失留痕（三路径同判据）
                boolean hasHub = dirs.stream().anyMatch(managed -> "hub".equals(managed.source()));
                if (dirs.isEmpty() || !hasHub) {
                    LOGGER.warn("hub skill download dir lost in on-demand pass: {} "
                            + "(dir missing or superseded; reinstall via skill_hub_install)", name);
                }
                continue;
            }
            if (materializeIfChanged(row)) {
                rebuilt++;
            }
        }
        return new ReconcileReport(rebuilt, removed);
    }

    /**
     * 受管目录（标记归属名＋来源段；无标记目录不入索引）。
     *
     * @param dir 目录
     * @param source 受管标记的来源段（无分隔符时为空）
     */
    private record ManagedDir(java.io.File dir, String source) {
    }

    /**
     * 一次性建立受管目录索引（标记归属名→目录列表）——按名对账不再逐名全目录
     * 重扫；无标记目录（本地工具产物）不入索引，永不入删除面。
     *
     * @return 名→目录列表（无受管目录时为空表）
     */
    private java.util.Map<String, java.util.List<ManagedDir>> indexManagedDirs() {
        java.util.Map<String, java.util.List<ManagedDir>> index = new java.util.HashMap<>();
        java.io.File[] dirs = materializeRoot.toFile().listFiles(java.io.File::isDirectory);
        if (dirs == null) {
            return index;
        }
        for (java.io.File dirFile : dirs) {
            Path marker = dirFile.toPath().resolve(MANAGED_MARKER);
            if (!Files.exists(marker)) {
                continue;
            }
            String content;
            try {
                content = Files.readString(marker, StandardCharsets.UTF_8).strip();
            } catch (IOException ex) {
                continue;
            }
            int tab = content.lastIndexOf('\t');
            String markerName = tab < 0 ? content : content.substring(0, tab);
            String markerSource = tab < 0 ? "" : content.substring(tab + 1);
            index.computeIfAbsent(markerName, key -> new java.util.ArrayList<>())
                    .add(new ManagedDir(dirFile, markerSource));
        }
        return index;
    }

    /**
     * 按名移除受管目录（只删标记归属该名的目录；本地无标记目录不动——
     * 所有权判据与反向对账同源）。
     *
     * @param dirs 该名受管目录（索引预取）
     * @param name 技能名
     * @param keepSource 保留该来源的目录（null＝不留，全删）
     * @return 实际移除成功的目录数（删除失败不计入，失败目录由周期反向对账兜底重试）
     */
    private int removeManagedDirs(final java.util.List<ManagedDir> dirs, final String name,
            final String keepSource) {
        int removed = 0;
        for (ManagedDir managed : dirs) {
            if (keepSource != null && keepSource.equals(managed.source())) {
                continue;
            }
            if (remove(managed.dir(), name, keepSource == null ? "no effective row"
                    : "superseded by " + keepSource)) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * 内容变化才落盘（mtime 稳定性——消费面 core SkillManager 的
     * updateAtCache/refreshIncrementally 按文件 mtime 增量刷新，无条件重写
     * 全部 SKILL.md 会打爆其缓存，增量修法在生产面生效的前提）。
     *
     * @param row 生效行
     * @return true＝内容有变化已写盘
     */
    private boolean materializeIfChanged(final DaAgentSkillStore.SkillRow row) {
        try {
            Path dir = materializeRoot.resolve(safeName(row.name()));
            String target = renderSkillMd(row);
            String markerTarget = row.name() + "\t" + row.source();
            Path file = dir.resolve("SKILL.md");
            Path marker = dir.resolve(MANAGED_MARKER);
            // 变更检测两文件同检（marker 半态不因内容相等早退——半态在重试面整写）
            if (java.nio.file.Files.exists(file) && java.nio.file.Files.exists(marker)
                    && java.nio.file.Files.readString(file).equals(target)
                    && java.nio.file.Files.readString(marker).strip().equals(markerTarget)) {
                return false;
            }
            if (java.nio.file.Files.exists(marker) && java.nio.file.Files.exists(file)
                    && !java.nio.file.Files.readString(marker).strip().equals(markerTarget)) {
                // 同名目录换源覆写（如 hub 下载目录被 manual 生效行接管）——留痕
                LOGGER.warn("materialization dir source switched for {}: {} -> {}",
                        row.name(), java.nio.file.Files.readString(marker).strip(), markerTarget);
            }
            writeMaterialization(dir, row, target);
            return true;
        } catch (java.io.IOException ex) {
            LOGGER.error("skill materialization failed: {} -- {}", row.name(), ex.getMessage());
            // 失败名进下拍重试集（增量化移除了每拍全量自愈——磁盘满等瞬时
            // 故障恢复后由 pendingRetry 承载追平，不待重启）
            pendingRetry.add(row.name());
            return false;
        }
    }

    /**
     * 目录受管标记的 source 段（内容驱动扫式——匹配集窄于 hasManagedDirFor
     * （后者另接受裸名 marker 兜底，本方法只认 {@code name\t} 前缀——
     * 裸名形态当前全部写方不可达，分叉仅理论）：
     * hub 安装目录名与 DB 行名互相独立，路径直查会系统性 miss）。
     *
     * @param name 技能名
     * @return source 段（无可匹配的受管标记、读失败或标记无分隔符时为空）
     */
    private java.util.Optional<String> dirMarkerSource(final String name) {
        java.io.File[] dirs = materializeRoot.toFile().listFiles(java.io.File::isDirectory);
        if (dirs == null) {
            return java.util.Optional.empty();
        }
        for (java.io.File dirFile : dirs) {
            Path marker = dirFile.toPath().resolve(MANAGED_MARKER);
            if (!java.nio.file.Files.exists(marker)) {
                continue;
            }
            try {
                String content = java.nio.file.Files.readString(marker).strip();
                if (content.startsWith(name + "\t")) {
                    int tab = content.lastIndexOf('\t');
                    return tab < 0 ? java.util.Optional.empty()
                            : java.util.Optional.of(content.substring(tab + 1));
                }
            } catch (java.io.IOException ex) {
                continue;
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * 目录标记 source 段判 hub（下载目录在场判据——两对账路径同判据同留痕）。
     *
     * @param name 技能名
     * @return true＝source 段为 hub
     */
    private boolean isHubDirSource(final String name) {
        return dirMarkerSource(name).map(source -> "hub".equals(source)).orElse(false);
    }

    /**
     * 落盘（SKILL.md 与受管标记——标记失败即整名重试：半态在重试面整写）。
     *
     * @param dir 目标目录
     * @param row 生效行
     * @param target SKILL.md 目标内容
     * @throws java.io.IOException 落盘失败（调用方进重试集）
     */
    private void writeMaterialization(final Path dir, final DaAgentSkillStore.SkillRow row,
            final String target) throws java.io.IOException {
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.writeString(dir.resolve("SKILL.md"), target,
                java.nio.charset.StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(dir.resolve(MANAGED_MARKER),
                row.name() + "\t" + row.source(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Hub 安装登记（download 落盘后写受管标记——标记内容为行名，反向对账
     * 据此判定所有权；skill_create 等本地工具无标记，永不入删除面）。
     *
     * @param installDir Hub 安装目录（download 落盘所在目录）
     * @param rowName 技能行名
     */
    public void registerHubInstall(final Path installDir, final String rowName) {
        try {
            Files.writeString(installDir.resolve(MANAGED_MARKER), rowName + "\thub",
                    StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.warn("hub-install marker write failed: {} -- {}", rowName, ex.getMessage());
        }
    }

    private boolean hasManagedDirFor(final String rowName) {
        java.io.File[] dirs = materializeRoot.toFile().listFiles(java.io.File::isDirectory);
        if (dirs == null) {
            return false;
        }
        for (java.io.File dir : dirs) {
            Path marker = dir.toPath().resolve(MANAGED_MARKER);
            if (!Files.exists(marker)) {
                continue;
            }
            try {
                String content = Files.readString(marker, StandardCharsets.UTF_8).strip();
                if (content.startsWith(rowName + "\t") || content.equals(rowName)) {
                    return true;
                }
            } catch (IOException ex) {
                continue;
            }
        }
        return false;
    }

    private int removeDirectoriesWithoutEffectiveRow() {
        java.io.File[] dirs = materializeRoot.toFile().listFiles(java.io.File::isDirectory);
        if (dirs == null) {
            return 0;
        }
        int removed = 0;
        for (java.io.File dirFile : dirs) {
            // 所有权判据＝受管标记（内容 name\tsource）；skill_create 等本地
            // 工具目录无标记——永不入删除面
            Path marker = dirFile.toPath().resolve(MANAGED_MARKER);
            if (!Files.exists(marker)) {
                continue;
            }
            String content;
            try {
                content = Files.readString(marker, StandardCharsets.UTF_8).strip();
            } catch (IOException ex) {
                continue;
            }
            int tab = content.lastIndexOf('\t');
            if (tab < 0) {
                continue;
            }
            String markerName = content.substring(0, tab);
            String markerSource = content.substring(tab + 1);
            java.util.Optional<DaAgentSkillStore.SkillRow> effective =
                    skillStore.findEffectiveByName(markerName);
            if (effective.isEmpty()) {
                if (remove(dirFile, markerName, "no effective row")) {
                    removed++;
                }
                continue;
            }
            // 生效行 source 与标记 source 不同：本目录是失势残留（hub 装载后
            // manual 物化目录失势，或 hub 失效后下载目录失势）——移除；hub 侧
            // 无自动重下载（重装经 skill_hub_install——无假恢复承诺）
            if (!effective.get().source().equals(markerSource)
                    && remove(dirFile, markerName, "superseded by " + effective.get().source())) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * 删除受管目录（所有权判定后调用）。
     *
     * @param dirFile 目录
     * @param rowName 归属名（留痕）
     * @param reason 移除原因（留痕）
     * @return true＝删除成功（失败仅记 ERROR，由周期反向对账兜底重试）
     */
    private boolean remove(final java.io.File dirFile, final String rowName, final String reason) {
        try {
            deleteRecursively(dirFile.toPath());
            LOGGER.info("stale managed skill dir removed: {} (row={}, {})",
                    dirFile.getName(), rowName, reason);
            return true;
        } catch (IOException ex) {
            LOGGER.error("stale skill dir removal failed: {} -- {}", dirFile.getName(),
                    ex.getMessage());
            return false;
        }
    }

    private static void deleteRecursively(final Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var entries = Files.list(path)) {
                for (Path entry : entries.toList()) {
                    deleteRecursively(entry);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    /**
     * 渲染 SKILL.md（front matter＋prompt 正文——DaSkillToolsMount 扫描
     * 注册面消费的形态）。
     *
     * <p>字段对译（源列→front matter，按 core 消费语义裁剪）：name→name/
     * description→description（展示面）；model_role→model_role（core 不消费
     * ——保留给管理面）；source→source（所有权标记）。<b>tools 列不物化</b>：
     * DA 行的 tools 是「引用既有工具」的清单语义（TS skill-loader 同源），
     * core SkillUseRail 把 front matter tools 当<b>自有工具注册</b>——原样
     * 写入会与宿主内建工具 id 冲突（issue 454 B-2：有激活技能时建 agent
     * 必挂）；引用信息由 agent_skills 行 tools 列承载，不丢失。</p>
     *
     * @param row 生效行
     * @return SKILL.md 文本
     */
    static String renderSkillMd(final DaAgentSkillStore.SkillRow row) {
        StringBuilder md = new StringBuilder();
        md.append("---\n");
        md.append("name: ").append(yamlName(row.name())).append('\n');
        md.append("description: \"").append(yamlEscape(sanitizeLine(row.description()))).append("\"\n");
        if (row.modelRole() != null && !row.modelRole().isBlank()) {
            md.append("model_role: \"").append(yamlEscape(sanitizeLine(row.modelRole()))).append("\"\n");
        }
        md.append("source: ").append(sanitizeLine(row.source())).append('\n');
        md.append("---\n\n");
        md.append(row.prompt() == null ? "" : row.prompt());
        return md.toString();
    }

    /**
     * front matter 的 name 值：行原名（写安全化的名字的话，中文名技能在列表里成了 {@code ____-2adbc83b}）。
     * 只含 [a-zA-Z0-9_-] 的名字照旧不加引号（已物化的 SKILL.md 内容不变，不触发重写），其余加双引号转义。
     *
     * @param name 行名
     * @return YAML 标量
     */
    static String yamlName(final String name) {
        String value = sanitizeLine(name);
        if (value.matches("[a-zA-Z0-9_-]+")) {
            return value;
        }
        return "\"" + yamlEscape(value) + "\"";
    }

    /**
     * 物化目录的技能改用行原名登记。core 按目录名登记技能，中文名的行物化目录是安全化的
     * 名字（如 {@code ____-2adbc83b}），list_skills / skill_search 和系统提示词的技能段都显示这个名字。这里把带受管
     * 标记、来源不是 hub、标记里的行名与登记名不同的技能，按 SKILL.md 头部的 name（物化时写入的行原名）重新登记；
     * 目录名不变。hub 安装的目录名就是行名，不动。重新登记失败（原名已被别的目录占用等）时退回按目录名登记。
     *
     * @param manager 技能注册表（已按目录名登记过）
     * @return 改用原名登记的技能数
     */
    public static int adoptOriginalNames(final SkillManager manager) {
        int adopted = 0;
        for (Skill skill : manager.getAll()) {
            Path dir = skill.getDirectory();
            java.util.Optional<String> rowName = dir == null ? java.util.Optional.empty() : materializedRowName(dir);
            if (rowName.isEmpty() || rowName.get().equals(skill.getName())) {
                continue;
            }
            manager.unregister(skill.getName());
            try {
                if (manager.register(dir, false, true).stream()
                        .anyMatch(registered -> rowName.get().equals(registered.getName()))) {
                    adopted++;
                }
            } catch (IOException | IllegalArgumentException | IllegalStateException ex) {
                LOGGER.warn("skill {} keeps its directory name {}: {}", rowName.get(), skill.getName(),
                        ex.getMessage());
                restoreByDirectory(manager, dir);
            }
        }
        return adopted;
    }

    private static void restoreByDirectory(final SkillManager manager, final Path dir) {
        try {
            manager.register(dir, false, false);
        } catch (IOException | IllegalArgumentException | IllegalStateException ex) {
            LOGGER.warn("skill dir re-register failed: {} -- {}", dir.getFileName(), ex.getMessage());
        }
    }

    /**
     * 目录受管标记里的行名（只认物化写下的“行名 + 制表符 + 来源”，来源是 hub 的不算——hub 安装目录名就是行名）。
     *
     * @param dir 技能目录
     * @return 行名；无标记、读不了或 hub 来源时为空
     */
    static java.util.Optional<String> materializedRowName(final Path dir) {
        Path marker = dir.resolve(MANAGED_MARKER);
        if (!Files.isRegularFile(marker)) {
            return java.util.Optional.empty();
        }
        try {
            String content = Files.readString(marker, StandardCharsets.UTF_8).strip();
            int tab = content.lastIndexOf('\t');
            if (tab <= 0 || "hub".equals(content.substring(tab + 1))) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(content.substring(0, tab));
        } catch (IOException ex) {
            return java.util.Optional.empty();
        }
    }

    private static String yamlEscape(final String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String sanitizeLine(final String value) {
        return value == null ? "" : value.replace("\n", " ").strip();
    }

    /**
     * 目录名安全化（字符集 [a-zA-Z0-9_-]，越界替换下划线）。skill_invoke / skill_update / skill_delete 按原名找
     * 技能时也用它算出目录名（原名登记没成功时的退路）。
     *
     * @param name 技能名
     * @return 安全段
     */
    public static String safeName(final String name) {
        if (name == null || name.isBlank()) {
            return "member";
        }
        String sanitized = name.replaceAll("[^a-zA-Z0-9_-]", "_");
        // 消歧：净化改变了名字（如中文名）时附短哈希——多行不共目录
        if (!sanitized.equals(name)) {
            sanitized = sanitized + "-" + Integer.toHexString(name.hashCode());
        }
        return sanitized;
    }
}
