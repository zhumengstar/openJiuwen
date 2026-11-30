/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.skill;

import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.BucketExistsArgs;
import io.minio.errors.MinioException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;

/**
 * MinIO 配置（批次C）。Skill 文件存储（S3 兼容）。
 * 服务地址与端口经环境变量 MINIO_ENDPOINT 注入，访问凭证经 MINIO_ACCESS_KEY/MINIO_SECRET_KEY 注入（无默认弱口令）。
 *
 * @since v1.0.0
 */
@Configuration
public class MinioConfig {
    private static final Logger log = LoggerFactory.getLogger(MinioConfig.class);

    @Value("${minio.endpoint:__YOUR_BASE_URL__}")
    private String endpoint;
    @Value("${minio.access-key:}")
    private String accessKey;
    @Value("${minio.secret-key:}")
    private String secretKey;
    @Value("${minio.bucket:skills}")
    private String bucket;
    @Value("${minio.tools-bucket:tools}")
    private String toolsBucket;
    @Value("${minio.uploads-bucket:uploads}")
    private String uploadsBucket;

    /**
     * 执行 minioClient 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @Bean
    public MinioClient minioClient() {
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
    }

    /**
     * 执行 minioBucket 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @Bean
    public String minioBucket() {
        return bucket;
    }

    @PostConstruct
    void ensureBucket() {
        try {
            // 用构造的 client 直接检查 bucket（避免循环依赖）
            MinioClient client = MinioClient.builder()
                    .endpoint(endpoint).credentials(accessKey, secretKey).build();
            // skills bucket(Skill 文件存储)
            ensureBucket(client, bucket);
            // tools bucket(工具文件存储,给人下载的独立资源)
            ensureBucket(client, toolsBucket);
            // uploads bucket(用户上传文件存储,子智能体 HTTP 下载)
            ensureBucket(client, uploadsBucket);
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException e) {
            // 边界兜底：MinIO 复合调用（bucketExists + makeBucket）失败不阻断启动
            log.warn("MinIO init failed (file storage unavailable, upload/download will fail): {}", e.getMessage());
        }
    }

    private void ensureBucket(MinioClient client, String name)
            throws MinioException, IOException, InvalidKeyException, NoSuchAlgorithmException {
        boolean isExists = client.bucketExists(BucketExistsArgs.builder().bucket(name).build());
        if (!isExists) {
            client.makeBucket(MakeBucketArgs.builder().bucket(name).build());
            log.info("MinIO bucket created: {}", name);
        } else {
            log.info("MinIO bucket exists: {}", name);
        }
    }

    public String getBucket() {
        return bucket;
    }
    public String getToolsBucket() {
        return toolsBucket;
    }
    public String getUploadsBucket() {
        return uploadsBucket;
    }
}
