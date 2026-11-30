/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.tool;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.MinioException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具管理 Controller — 给人下载的独立资源(区别于 SkillController:不绑 Agent/岗位、无发布流程、任意文件)。
 * /api/skills 是给智能体用的能力包(绑 Agent + 发布 + SKILL.md 校验);/api/tools 是给人用的(上传即可见 + 任意文件)。
 * 
 * <p>文件存 MinIO(bucket=tools),元数据入库。上传即可见(无 draft/published)。
 * <p>用户侧经 /api/user/tools 拉全部工具(不分岗位),下载走 /api/tools/{name}/download。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/tools")
public class ToolController {
    private static final Logger log = LoggerFactory.getLogger(ToolController.class);

    private final ToolRepository repo;
    private final MinioClient minio;
    private final String bucket;

    public ToolController(ToolRepository repo, MinioClient minio,
                          @Value("${minio.tools-bucket:tools}") String bucket) {
        this.repo = repo;
        this.minio = minio;
        this.bucket = bucket;
    }

    /**
     * 列表。 
     *
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list() {
        return repo.findAll().stream().map(this::toView).toList();
    }

    /**
     * 上传(任意文件 + 元数据)。multipart/form-data。不校验文件类型/内容结构(任意文件)。 
     *
     * @param file 文件。
     * @param name 名称。
     * @param description 描述。
     * @return 返回上传的结果。
     * @throws Exception 异常。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam("name") String name,
            @RequestParam(value = "description", required = false) String description) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件为空");
        }
        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || originalFilename.isBlank()) {
            originalFilename = name;
        }

        // 存 MinIO(objectKey 用 name,同名工具覆盖=更新)
        String objectKey = name;
        try (InputStream in = file.getInputStream()) {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket).object(objectKey)
                    .stream(in, file.getSize(), -1)
                    .contentType(file.getContentType() != null ? file.getContentType()
                            : MediaType.APPLICATION_OCTET_STREAM_VALUE)
                    .build());
        }

        // 元数据入库(name 为 PK,存在则更新)
        ToolEntity entity = repo.findById(name).orElseGet(ToolEntity::new);
        entity.setName(name);
        entity.setDescription(description == null ? "" : description);
        entity.setFilePath("minio://" + bucket + "/" + objectKey);
        entity.setFileSize(file.getSize());
        entity.setFileType(originalFilename);
        repo.save(entity);
        log.info("Tool uploaded: {} ({} bytes, orig={}) → MinIO {}/{}", name, file.getSize(), originalFilename, bucket,
                objectKey);
        return toView(entity);
    }

    /**
     * 更新元数据(不改文件)。 
     *
     * @param name 名称。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/{name}")
    public Map<String, Object> update(@PathVariable String name, @RequestBody Map<String, Object> body) {
        ToolEntity entity = repo.findById(name).orElseThrow();
        if (body.get("description") instanceof String description) {
            entity.setDescription(description);
        }
        repo.save(entity);
        return toView(entity);
    }

    /**
     * 删除(文件 + 库)。 
     *
     * @param name 名称。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{name}")
    public Map<String, Object> delete(@PathVariable String name) {
        try {
            minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(name).build());
        } catch (MinioException | java.io.IOException | InvalidKeyException | NoSuchAlgorithmException e) {
            log.warn("MinIO delete tool {}: {}", name, e.getMessage());
        }
        repo.deleteById(name);
        log.info("Tool deleted: {}", name);
        return Map.of("ok", true);
    }

    /**
     * 下载(Content-Disposition 用原始文件名 fileType;G.PRM.07:改 StreamingResponseBody,
     * MinIO 流在响应体 lambda 内 try-with-resources 关闭,成功/异常均释放;对前端字节流等价)。
     *
     * @param name 名称。
     * @return 返回下载的结果。
     */
    @GetMapping("/{name}/download")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable String name) {
        ToolEntity entity = repo.findById(name).orElseThrow(() -> new IllegalArgumentException("工具不存在: " + name));
        String filename = entity.getFileType() != null && !entity.getFileType().isBlank() ? entity.getFileType() : name;
        StreamingResponseBody body = out -> {
            try (InputStream stream = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(name).build())) {
                stream.transferTo(out);
            } catch (MinioException | InvalidKeyException | NoSuchAlgorithmException e) {
                throw new IOException("读取工具文件失败: " + name + ": " + e.getMessage(), e);
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                .body(body);
    }

    private Map<String, Object> toView(ToolEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", e.getName());
        v.put("description", e.getDescription());
        v.put("fileType", e.getFileType());
        v.put("fileSize", e.getFileSize());
        v.put("updatedAt", e.getUpdatedAt() == null ? null : e.getUpdatedAt().toLocalDate().toString());
        return v;
    }
}
