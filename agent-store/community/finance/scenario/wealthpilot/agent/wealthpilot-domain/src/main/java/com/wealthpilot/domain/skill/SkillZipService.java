/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import java.util.stream.Stream;

/**
 * 技能 zip 导入/导出（移植 Python backend/app/api/admin_skills.py：_zip_skill_dirs /
 * export_all_skills / export_skill / import_skills）。
 *
 * <p>导出条目形如 {@code <slug>/SKILL.md}（含技能目录内全部附件文件）；导入上限：压缩包 20MB /
 * 200 条目（含重名）/ 解压后单条目 20MB 且累计 200MB（后两项为 Java 侧 zip 炸弹加固，见常量注释），
 * zip-slip 全套防护（反斜杠 / 绝对路径 / 盘符 / ".." / resolve 越界 → 整体拒绝 400 语义）。
 * 校验全部通过后才落盘任何文件（与 Python「先遍历 namelist 校验分组、再统一解压」的顺序一致）。</p>
 *
 * <p>与 Python 的两处刻意偏差（以实施计划/任务书为准）：①超 20MB 抛 400 语义
 * （Python 为 413）；②顶层技能目录缺 SKILL.md → skipped（Python 为整体 400）。</p>
 *
 * @since 0.1.0
 */
@Service
public class SkillZipService {
    /**
     * Python _MAX_IMPORT_ENTRIES 同款（含重名条目——Python zf.namelist() 按中央目录逐条计数）
     */
    static final int MAX_IMPORT_ENTRIES = 200;
    /**
     * Python _MAX_IMPORT_BYTES 同款（20MB，压缩后体积）
     */
    static final long MAX_IMPORT_BYTES = 20L * 1024L * 1024L;
    /**
     * Java 侧 DoS 加固（Python 无此上限，但 Python 逐条目流式落盘、峰值内存=单条目；
     * Java 为实现「全部校验通过后才落盘」先整包读入内存，必须设解压后上限防 zip 炸弹 OOM）：
     * 单条目解压后体积上限，与压缩包整体上限同为 20MB。
     */
    static final long MAX_ENTRY_UNCOMPRESSED_BYTES = MAX_IMPORT_BYTES;
    /**
     * Java 侧 DoS 加固：整包累计解压后体积上限 200MB（deflate 压缩比可达 ~1000:1）
     */
    static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 200L * 1024L * 1024L;

    private final FileSkillStore skillStore;

    /**
     * SkillZipService.
     *
     * @param skillStore skillStore
     */
    public SkillZipService(FileSkillStore skillStore) {
        this.skillStore = skillStore;
    }

    /**
     * 导入结果（Python import_skills 返回 {"imported":[...], "skipped":[...]} 移植；
     * 列表保持 zip 内出现顺序——LinkedHashMap 分组序）。
     *
     * @param imported imported
     * @param skipped skipped
     * @return result
     * @since 0.1.0
     */
    public record ImportResult(List<String> imported, List<String> skipped) {
    }

    /**
     * 全量导出（Python export_all_skills 移植）：无可导出技能 → 404 语义
     *
     * @return result
     */
    public byte[] exportAll() {
        List<Path> dirs = skillStore.listSkillDirs();
        if (dirs.isEmpty()) {
            throw new SkillNotFoundException("没有可导出的技能");
        }
        return zipSkillDirs(dirs);
    }

    /**
     * 单技能导出（Python export_skill 移植）：不存在 → 404 语义
     *
     * @param name name
     * @return result
     */
    public byte[] exportOne(String name) {
        String slug = FileSkillStore.validateSlug(name);
        Path dir = skillStore.skillsDir().resolve(slug);
        if (!Files.isRegularFile(dir.resolve("SKILL.md"))) {
            throw new SkillNotFoundException("技能不存在");
        }
        return zipSkillDirs(List.of(dir));
    }

    /**
     * 导入技能 zip（Python import_skills 移植；结构须为 &lt;slug&gt;/SKILL.md）。
     * 同名技能默认跳过；overwrite=true 时先整体删除再解压替换（shutil.rmtree 同款）。
     * 缺 SKILL.md 的顶层目录 → skipped（任务书语义；Python 原版整体 400）。
     * agent 缓存失效（Python runtime.drop_all_agents）由 api 层在写成功后触发（Phase 5b）。
     *
     * @param zip zip
     * @param overwrite overwrite
     * @return result
     */
    public ImportResult importZip(byte[] zip, boolean overwrite) {
        if (zip == null || zip.length == 0) {
            throw new SkillValidationException("请求体为空（应为 zip 文件）");
        }
        if (zip.length > MAX_IMPORT_BYTES) {
            throw new SkillValidationException("压缩包超过 20MB 上限");
        }
        if (!hasZipMagic(zip)) {
            // Python zipfile.ZipFile 对非 zip 字节抛 BadZipFile → 400；
            // Java ZipInputStream 对垃圾字节静默返回 null（不抛异常），故显式校验魔数对齐文案
            throw new SkillValidationException("不是有效的 zip 文件");
        }

        // 边流式解压边执行上限检查（条目数含重名、单条目/累计解压字节），全部通过后才进入路径校验与写盘
        LinkedHashMap<String, byte[]> entries = readEntries(zip);

        Path root = skillStore.skillsDir();
        LinkedHashMap<String, List<ImportEntry>> groups = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            String zname = entry.getKey();
            if (zname.endsWith("/")) { // 目录条目跳过（Python 同款）
                continue;
            }
            List<String> parts = new ArrayList<>();
            for (String p : zname.split("/")) {
                if (!p.isEmpty()) {
                    parts.add(p);
                }
            }

            // zip-slip 防护（Python unsafe 判定同款）：绝对路径 / ".." / 反斜杠 / 盘符冒号
            boolean unsafe = zname.startsWith("/")
                    || parts.contains("..")
                    || parts.stream().anyMatch(p -> p.contains("\\") || p.contains(":"));
            if (unsafe) {
                throw new SkillValidationException("压缩包含不安全路径：" + zname);
            }
            if (parts.size() < 2) {
                throw new SkillValidationException("文件必须位于技能子目录内：" + zname);
            }
            String slug = FileSkillStore.validateSlug(parts.get(0));
            Path target = root;
            for (String p : parts) {
                target = target.resolve(p);
            }
            target = target.normalize();
            if (!target.startsWith(root)) { // resolve 后越界（双保险；正常被上面拦截）
                throw new SkillValidationException("压缩包含越界路径：" + zname);
            }
            groups.computeIfAbsent(slug, k -> new ArrayList<>())
                    .add(new ImportEntry(target, entry.getValue()));
        }
        if (groups.isEmpty()) {
            throw new SkillValidationException("压缩包中没有技能目录（需 <技能名>/SKILL.md 结构）");
        }

        List<String> imported = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Map.Entry<String, List<ImportEntry>> group : groups.entrySet()) {
            String slug = group.getKey();
            List<ImportEntry> files = group.getValue();

            // 任务书语义：顶层目录缺 SKILL.md → skipped（Python 为整体 400，见类注释偏差说明）
            boolean hasSkillMd = files.stream()
                    .anyMatch(f -> f.target().getFileName().toString().equals("SKILL.md"));
            if (!hasSkillMd) {
                skipped.add(slug);
                continue;
            }
            Path skillDir = root.resolve(slug);
            try {
                if (Files.exists(skillDir)) {
                    if (!overwrite) {
                        skipped.add(slug);
                        continue;
                    }
                    FileSkillStore.deleteRecursively(skillDir); // 整体替换：先 rmtree 再解压
                }
                Files.createDirectories(skillDir);
                for (ImportEntry f : files) {
                    Files.createDirectories(f.target().getParent());
                    Files.write(f.target(), f.data());
                }
            } catch (IOException e) {
                throw new UncheckedIOException("解压技能失败: " + slug, e);
            }
            imported.add(slug);
        }
        return new ImportResult(imported, skipped);
    }

    private record ImportEntry(Path target, byte[] data) {
    }

    /**
     * Python _zip_skill_dirs 移植：条目名 = 技能目录相对其父目录的 posix 路径（<slug>/...），DEFLATE 压缩
     *
     * @param dirs dirs
     * @return result
     */
    private byte[] zipSkillDirs(List<Path> dirs) {
        ByteArrayOutputStream bytesOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytesOut)) {
            for (Path dir : dirs) {
                List<Path> files;
                try (Stream<Path> walk = Files.walk(dir)) {
                    files = walk.filter(Files::isRegularFile).sorted().toList(); // sorted(rglob) 同序
                }
                for (Path f : files) {
                    String entryName = dir.getParent().relativize(f).toString().replace('\\', '/');
                    zos.putNextEntry(new ZipEntry(entryName));
                    Files.copy(f, zos);
                    zos.closeEntry();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("打包技能 zip 失败", e);
        }
        return bytesOut.toByteArray();
    }

    /**
     * 流式读取全部条目，「先限后解」：
     * <ul>
     * <li>条目计数逐条递增、超限立即拒绝（含重名条目——Python zf.namelist() 计数同款；
     * map 按名去重会漏计，故计数独立于 map.size()）；</li>
     * <li>每个条目带阈值读取：单条目解压后 &gt;{@link #MAX_ENTRY_UNCOMPRESSED_BYTES} 或
     * 累计 &gt;{@link #MAX_TOTAL_UNCOMPRESSED_BYTES} 立即中止（zip 炸弹防护，绝不 readAllBytes 整条目进堆）。</li>
     * </ul>
     */
    private static LinkedHashMap<String, byte[]> readEntries(byte[] zip) {
        LinkedHashMap<String, byte[]> entries = new LinkedHashMap<>();
        long totalUncompressed = 0;
        int entryCount = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entryCount > MAX_IMPORT_ENTRIES) {
                    throw new SkillValidationException("压缩包条目超过 " + MAX_IMPORT_ENTRIES + " 个上限");
                }
                if (entry.isDirectory()) {
                    entries.put(entry.getName(), new byte[0]);
                    continue;
                }
                long budget = Math.min(MAX_ENTRY_UNCOMPRESSED_BYTES,
                        MAX_TOTAL_UNCOMPRESSED_BYTES - totalUncompressed);
                byte[] data = readAtMost(zis, budget);
                totalUncompressed += data.length;
                entries.put(entry.getName(), data);
            }
        } catch (IOException e) {
            throw new SkillValidationException("不是有效的 zip 文件");
        }
        return entries;
    }

    /**
     * 至多读取 limit 字节；超出立即抛 400 语义异常（解压后体积上限，Java 侧 zip 炸弹防护）
     *
     * @param zis zis
     * @param limit limit
     * @return result
     * @throws IOException when error
     */
    private static byte[] readAtMost(ZipInputStream zis, long limit) throws IOException {
        ByteArrayOutputStream bytesOut = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = zis.read(buf)) != -1) {
            total += n;
            if (total > limit) {
                throw new SkillValidationException("压缩包解压后体积超过上限");
            }
            bytesOut.write(buf, 0, n);
        }
        return bytesOut.toByteArray();
    }

    /**
     * 合法 zip 以本地文件头 PK\x03\x04 或空归档中央目录头 PK\x05\x06 开头
     *
     * @param zip zip
     * @return result
     */
    private static boolean hasZipMagic(byte[] zip) {
        if (zip.length < 4 || zip[0] != 'P' || zip[1] != 'K') {
            return false;
        }
        return (zip[2] == 3 && zip[3] == 4) || (zip[2] == 5 && zip[3] == 6);
    }
}
