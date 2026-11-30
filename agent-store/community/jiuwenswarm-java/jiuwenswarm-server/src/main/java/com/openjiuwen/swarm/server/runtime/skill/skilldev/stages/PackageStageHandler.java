/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevContext;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.StageHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * PACKAGE 阶段：把 skill/ 目录打包成 .skill（zip）文件.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/package_stage.py}.
 * Walks the skill directory, applies the
 * {@code PackageStageConstants} exclusion rules (dirs, files,
 * root-level dirs, globs), writes a zip with ZIP_DEFLATED, and
 * emits ARTIFACT_READY with size + path. Advances to
 * DESC_OPTIMIZE_CONFIRM (suspension point).</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Zip writing: done (uses java.util.zip).</li>
 *   <li>Exclusion rules: done (reuses PackageStageConstants).</li>
 *   <li>ARTIFACT_READY emit: done.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class PackageStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(PackageStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        Path skillDir = ctx.getWorkspace().resolve("skill");
        Path outputDir = ctx.getWorkspace().resolve("output");
        String skillName = "skill";
        if (ctx.getState().plan() != null) {
            Object n = ctx.getState().plan().get("skill_name");
            if (n != null && !String.valueOf(n).isEmpty()) {
                skillName = String.valueOf(n);
            }
        }
        String skillFilename = skillName + ".skill";
        Path skillPath = outputDir.resolve(skillFilename);

        return ctx.emit(SkillDevEventType.PROGRESS,
                        Map.of("message", "正在打包 " + skillFilename + "..."))
                .thenCompose(v -> zipSkillDirAsync(skillDir, skillPath))
                .thenCompose(zipPath -> {
                    long size = 0L;
                    try {
                        size = Files.size(zipPath);
                    } catch (IOException ex) {
                        LOG.warn("[PackageStage] stat zip 失败: {}", ex.getMessage());
                    }
                    ctx.getState().setZipPath(zipPath.toString());
                    ctx.getState().setZipSize((int) Math.min(size, Integer.MAX_VALUE));
                    Map<String, Object> artifact = new LinkedHashMap<>();
                    artifact.put("id", "skill_package");
                    artifact.put("name", skillFilename);
                    artifact.put("type", "skill_package");
                    artifact.put("size_bytes", size);
                    artifact.put("browsable", true);
                    artifact.put("downloadable", true);
                    return ctx.emit(SkillDevEventType.ARTIFACT_READY,
                            Map.of("artifact", artifact));
                })
                .thenApply(v -> new StageResult(SkillDevStage.DESC_OPTIMIZE_CONFIRM))
                .toCompletableFuture();
    }

    /**
     * Walk {@code skillDir} and zip every non-excluded file. Mirrors
     * Python's {@code _zip_skill_dir} + {@code _should_exclude}.
     */
    private CompletionStage<Path> zipSkillDirAsync(Path skillDir, Path zipPath) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Files.createDirectories(zipPath.getParent());
                try (OutputStream os = Files.newOutputStream(zipPath);
                     ZipOutputStream zos = new ZipOutputStream(os)) {
                    walkAndZip(skillDir, skillDir, zos);
                } catch (IOException ex) {
                    LOG.warn("[PackageStage] 创建 zip 失败: {}", ex.getMessage());
                    return zipPath;
                }
                long size = Files.size(zipPath);
                LOG.info("[PackageStage] 打包完成: {} ({} bytes)", zipPath, size);
            } catch (IOException ex) {
                LOG.warn("[PackageStage] 处理失败: {}", ex.getMessage());
            }
            return zipPath;
        });
    }

    private void walkAndZip(Path root, Path current, ZipOutputStream zos) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(current)) {
            for (Path entry : stream) {
                if (Files.isDirectory(entry)) {
                    if (PackageStageConstants.shouldExcludeDir(entry.getFileName().toString())) {
                        continue;
                    }
                    if (PackageStageConstants.shouldExcludeRootDir(
                            root.relativize(entry).toString())) {
                        continue;
                    }
                    walkAndZip(root, entry, zos);
                } else if (Files.isRegularFile(entry)) {
                    String relName = root.relativize(entry).toString();
                    if (PackageStageConstants.shouldExcludeFile(entry.getFileName().toString())) {
                        continue;
                    }
                    if (PackageStageConstants.shouldExcludeGlob(entry.getFileName().toString())) {
                        continue;
                    }
                    ZipEntry zipEntry = new ZipEntry(relName.replace('\\', '/'));
                    try {
                        zos.putNextEntry(zipEntry);
                        Files.copy(entry, zos);
                        zos.closeEntry();
                    } catch (IOException ex) {
                        LOG.warn("[PackageStage] 跳过文件 (写入失败): path={} error={}",
                                relName, ex.getMessage());
                    }
                }
            }
        }
    }
}
