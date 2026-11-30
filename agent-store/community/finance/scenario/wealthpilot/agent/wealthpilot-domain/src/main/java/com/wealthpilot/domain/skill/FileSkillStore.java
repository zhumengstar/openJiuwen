/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import com.wealthpilot.common.config.WealthpilotProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 文件系统真源的技能仓库（移植 Python backend/app/api/admin_skills.py：
 * SKILL.md 就是运行时真源，agent 建会话时直接扫描本目录）。
 *
 * <p>skills-dir 来自 {@link WealthpilotProperties.Agent#getSkillsDir()}，默认仓库根
 * skills/（现有 6 技能，随仓库分发）。路径安全双保险：slug 白名单
 * {@code ^[a-z0-9][a-z0-9-]*$}（Python _SLUG_RE 同款）+ resolve().normalize() 后必须仍在
 * skills-dir 内；SKILL.md 写入一律临时文件 + ATOMIC_MOVE 原子替换（防半写，实施计划风险 j）。</p>
 *
 * @since 0.1.0
 */
@Service
public class FileSkillStore {
    /**
     * slug 白名单：防斜杠/路径穿越（如 ../../ 或 Windows 盘符）——Python admin_skills.py _SLUG_RE 同款
     */
    private static final Pattern SLUG_RE = Pattern.compile("^[a-z0-9][a-z0-9-]*$");

    private final Path skillsDir;

    /**
     * FileSkillStore.
     *
     * @param properties properties
     */
    @Autowired
    public FileSkillStore(WealthpilotProperties properties) {
        this(Path.of(properties.getAgent().getSkillsDir()));
    }

    /**
     * 测试/复用入口（@TempDir 注入）；统一 absolute+normalize，后续 startsWith 越界判定才有稳定基准
     */
    FileSkillStore(Path skillsDir) {
        this.skillsDir = skillsDir.toAbsolutePath().normalize();
    }

    Path skillsDir() {
        return skillsDir;
    }

    /**
     * 技能目录列表（子目录含 SKILL.md 才算；按目录名排序——Python list_skills 的
     * sorted(skills_dir.iterdir()) 同序）。目录不存在 → 空列表（Python is_dir() 守卫同款）。
     */
    List<Path> listSkillDirs() {
        if (!Files.isDirectory(skillsDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(skillsDir)) {
            return stream.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve("SKILL.md")))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * 列表（Python admin_skills.py list_skills + _list_one 移植；读文件失败按 meta 空处理）
     *
     * @return result
     */
    public List<SkillRecord> list() {
        List<SkillRecord> out = new ArrayList<>();
        for (Path dir : listSkillDirs()) {
            Path md = dir.resolve("SKILL.md");
            SkillFrontmatter.Frontmatter fm;
            try {
                fm = SkillFrontmatter.parse(Files.readString(md, StandardCharsets.UTF_8));
            } catch (IOException e) {
                // Python _list_one: except OSError → meta = {}
                fm = SkillFrontmatter.parse("");
            }
            long mtime = 0L;
            try {
                mtime = Files.getLastModifiedTime(md).toMillis() / 1000L;
            } catch (IOException ignored) {
                // stat 失败保持 0（Python 无此分支——st_mtime 失败即抛；这里降级不影响列表语义）
            }
            String dirName = dir.getFileName().toString();

            // Python: meta.get("name") or dir_.name——空串也回落目录名
            String name = fm.name() == null || fm.name().isBlank() ? dirName : fm.name();
            out.add(new SkillRecord(name, fm.description(), dir, mtime));
        }
        return out;
    }

    /**
     * 详情（Python get_skill 移植）：不存在 → 404 语义 {@link SkillNotFoundException}
     *
     * @param name name
     * @return result
     */
    public SkillDetail get(String name) {
        String slug = validateSlug(name);
        Path md = resolveSkillDir(slug).resolve("SKILL.md");
        if (!Files.isRegularFile(md)) {
            throw new SkillNotFoundException("技能不存在");
        }
        String text;
        try {
            text = Files.readString(md, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取 SKILL.md 失败: " + md, e);
        }
        SkillFrontmatter.Frontmatter fm = SkillFrontmatter.parse(text);
        String display = fm.name() == null || fm.name().isBlank() ? slug : fm.name();
        return new SkillDetail(display, fm.description(), fm.body());
    }

    /**
     * 新建（Python create_skill 移植）：目录已存在 → 409 语义 {@link SkillConflictException}。
     * description/content 的 strip 与必填校验属请求体语义，由 api 层（Phase 5b）对齐 Python 控制器完成。
     *
     * @param name name
     * @param description description
     * @param content content
     * @return 归一化后的 slug
     */
    public String create(String name, String description, String content) {
        String slug = validateSlug(name);
        Path dir = resolveSkillDir(slug);
        if (Files.exists(dir)) {
            throw new SkillConflictException("技能已存在：" + slug);
        }
        try {
            Files.createDirectories(dir);
            atomicWrite(dir.resolve("SKILL.md"), SkillFrontmatter.rebuild(slug, description, content));
        } catch (IOException e) {
            throw new UncheckedIOException("写入 SKILL.md 失败: " + dir, e);
        }
        return slug;
    }

    /**
     * 更新（Python update_skill 移植）：SKILL.md 不存在 → 404 语义；返回 slug
     *
     * @param name name
     * @param description description
     * @param content content
     * @return result
     */
    public String update(String name, String description, String content) {
        String slug = validateSlug(name);
        Path md = resolveSkillDir(slug).resolve("SKILL.md");
        if (!Files.isRegularFile(md)) {
            throw new SkillNotFoundException("技能不存在");
        }
        try {
            atomicWrite(md, SkillFrontmatter.rebuild(slug, description, content));
        } catch (IOException e) {
            throw new UncheckedIOException("写入 SKILL.md 失败: " + md, e);
        }
        return slug;
    }

    /**
     * 删除（Python delete_skill 移植，含双保险：is_dir + resolve 后父目录必须仍是 skills-dir）。
     * 不满足 → 404 语义；成功递归删除整个技能目录（shutil.rmtree 同款）；返回 slug。
     *
     * @param name name
     * @return result
     */
    public String delete(String name) {
        String slug = validateSlug(name);
        Path dir = resolveSkillDir(slug);
        if (!Files.isDirectory(dir) || !skillsDir.equals(dir.normalize().getParent())) {
            throw new SkillNotFoundException("技能不存在");
        }
        try {
            deleteRecursively(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("删除技能目录失败: " + dir, e);
        }
        return slug;
    }

    /**
     * slug 归一化 + 白名单校验（Python _validate_slug 逐字移植：strip → lower → _/空格 转 -，
     * 不匹配 ^[a-z0-9][a-z0-9-]*$ → 400 语义）。
     * public：api 层（Phase 5b SkillAdminController）产出导出文件名 {slug}.zip 时复用同一归一化
     * （Python admin_skills.py 控制器内也直接调用 _validate_slug）。
     *
     * @param name name
     * @return result
     */
    public static String validateSlug(String name) {
        String slug = name == null ? "" : name.strip().toLowerCase(Locale.ROOT).replace('_', '-').replace(' ', '-');
        if (!SLUG_RE.matcher(slug).matches()) {
            throw new SkillValidationException("技能名不合法（仅小写字母/数字/连字符）：" + name);
        }
        return slug;
    }

    /**
     * 双保险之二：即便绕过白名单，resolve+normalize 后越出 skills-dir 也拒绝（400 语义）
     */
    Path resolveSkillDir(String slug) {
        Path dir = skillsDir.resolve(slug).normalize();
        if (dir.equals(skillsDir) || !dir.startsWith(skillsDir)) {
            throw new SkillValidationException("技能路径越界：" + slug);
        }
        return dir;
    }

    /**
     * 递归删除目录（shutil.rmtree / 导入 overwrite 整体替换共用；倒序 walk 后逐个 delete）
     */
    static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * 原子写：同目录临时文件 + Files.move ATOMIC_MOVE（防半写；不支持原子移动的文件系统降级普通替换）
     *
     * @param target target
     * @param text text
     * @throws IOException when error
     */
    private static void atomicWrite(Path target, String text) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + Long.toHexString(System.nanoTime()));
        try {
            Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp); // move 成功后为 no-op；失败路径清理临时文件
        }
    }
}
