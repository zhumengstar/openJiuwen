/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Skill 归属解析器：把 {@link SkillDirectoryBridge} 发布的 skill 根目录解析为
 * "根目录 → skill 名"索引（缓存，桥快照变化时重建），支持两件事：
 *
 * <ul>
 *   <li>{@link #resolve(String)}——从工具调用入参文本（命令、路径）中按
 *   "{root}/{skill名}/" 路径段归属 skill（挂 tool span 属性；needle 携带完整根
 *   路径，多实例多 root 下归属依然正确）；</li>
 *   <li>{@link #loadedSkillNames()}——当前已发布目录下的 skill 清单（诊断/调试用；
 *   部署级并集，不挂 span——tracer 上下文无可靠 agent 身份，多实例下无法
 *   正确收窄到单实例）。</li>
 * </ul>
 *
 * <p>归属是无状态纯路径匹配：skill 目录形态两种都认——根目录本身是 skill（含
 * SKILL.md）或根目录下每个含 SKILL.md 的子目录是一个 skill。路径分隔符统一按
 * "/" 归一后匹配（沙箱侧始终为 POSIX 形态）；内联执行（不经文件路径）与脚本被
 * 拷出 skill 目录执行两种情形不可归属，属已知边界。
 *
 * <p>索引缓存随桥快照变化重建，且按 TTL（默认 60 秒）到期重扫——同一根目录下
 * 运行期新增/删除的 skill 最迟一个 TTL 周期后反映到归属结果；启动期装载的 skill
 * 在首轮请求前即可见。
 *
 * @since 2026-09-23
 */
public class SkillAttributionResolver {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillAttributionResolver.class);
    private static final long DEFAULT_TTL_MILLIS = 60_000L;

    private final long ttlMillis;
    private volatile CachedIndex cachedIndex = CachedIndex.EMPTY;

    /**
     * Creates the resolver with the default index TTL (60 seconds).
     */
    public SkillAttributionResolver() {
        this(DEFAULT_TTL_MILLIS);
    }

    SkillAttributionResolver(long ttlMillis) {
        this.ttlMillis = ttlMillis;
    }

    /**
     * Returns the loaded skill names (sorted, deduplicated). Deployment-level union
     * across all published roots — diagnostics only, not stamped on spans.
     *
     * @return skill names (empty when no skill directory published or none found)
     */
    public List<String> loadedSkillNames() {
        return index().names();
    }

    /**
     * Resolves the owning skill name from a tool-call payload text (command, path).
     *
     * @param text serialized tool inputs (null-safe)
     * @return skill name when a "{root}/{skill}/" path segment is present
     */
    public Optional<String> resolve(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String normalized = text.replace('\\', '/');
        for (Needle needle : index().needles()) {
            if (normalized.contains(needle.haystack())) {
                return Optional.of(needle.name());
            }
        }
        return Optional.empty();
    }

    private CachedIndex index() {
        Set<String> snapshot = SkillDirectoryBridge.snapshot();
        CachedIndex current = cachedIndex;
        if (current.roots().equals(snapshot) && !current.isStale(ttlMillis)) {
            return current;
        }
        synchronized (this) {
            CachedIndex recheck = cachedIndex;
            if (!recheck.roots().equals(snapshot) || recheck.isStale(ttlMillis)) {
                cachedIndex = buildIndex(snapshot);
            }
            return cachedIndex;
        }
    }

    private static CachedIndex buildIndex(Set<String> roots) {
        List<String> names = new ArrayList<>();
        List<Needle> needles = new ArrayList<>();
        List<String> sortedRoots = new ArrayList<>(roots);
        Collections.sort(sortedRoots);
        for (String root : sortedRoots) {
            for (Path directory : skillDirectoriesOf(Path.of(root), 0)) {
                String name = directory.getFileName().toString();
                names.add(name);
                needles.add(new Needle(directory.toString().replace('\\', '/') + "/", name));
            }
        }
        List<String> dedupedNames = names.stream().distinct().sorted().toList();
        return new CachedIndex(Set.copyOf(roots), dedupedNames, needles, System.currentTimeMillis());
    }

    private static List<Path> skillDirectoriesOf(Path root, int depth) {
        if (depth > 32 || Files.isSymbolicLink(root)) {
            return List.of();
        }
        if (hasSkillMd(root)) {
            return root.getFileName() == null ? List.of() : List.of(root);
        }
        try (Stream<Path> children = Files.list(root)) {
            return children.filter(Files::isDirectory).filter(child -> {
                String name = child.getFileName().toString();
                return !name.startsWith(".") && !Set.of("output", "temp", "assets", "node_modules").contains(name);
            }).sorted().flatMap(child -> skillDirectoriesOf(child, depth + 1).stream()).toList();
        } catch (IOException | SecurityException e) {
            LOGGER.debug("skill attribution: cannot scan skill root {}: {}", root, e.getClass().getSimpleName());
            return List.of();
        }
    }

    private static boolean hasSkillMd(Path dir) {
        try (Stream<Path> children = Files.list(dir)) {
            return children.anyMatch(
                    path -> "SKILL.md".equalsIgnoreCase(path.getFileName().toString())
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
        } catch (IOException | SecurityException failure) {
            return false;
        }
    }

    private record CachedIndex(Set<String> roots, List<String> names, List<Needle> needles, long builtAtMillis) {
        private static final CachedIndex EMPTY = new CachedIndex(Set.of(), List.of(), List.of(), 0L);

        private boolean isStale(long ttlMillis) {
            return ttlMillis <= 0 || System.currentTimeMillis() - builtAtMillis >= ttlMillis;
        }
    }

    private record Needle(String haystack, String name) {
    }
}
