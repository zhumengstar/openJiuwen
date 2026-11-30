/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaAgentSkillStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 按名即时对账的真实数据面集成测试：H2（PostgreSQL 模式）承载真实
 * {@link DaAgentSkillStore} 的生效行 SQL，驱动 {@link DaSkillMaterializer#reconcileNames}
 * 走完整链路（生效行解析 → 物化 SKILL.md → 停用后反向移除）。
 *
 * @since 0.1.4
 */
class DaSkillMaterializerReconcileNamesTest {
    /**
     * 生效行物化后再停用，按名对账移除受管目录（真实 SQL 路径）。
     *
     * @param root 物化根
     * @throws Exception 物化文件读写失败
     */
    @Test
    void reconcileNames_realStore_materializesThenRemoves(@TempDir Path root) throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        String databaseName = "skill-reconcile-" + java.util.UUID.randomUUID();
        dataSource.setUrl("jdbc:h2:mem:" + databaseName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        try {
            jdbc.execute("CREATE TABLE agent_skills ("
                    + "id TEXT PRIMARY KEY, name TEXT NOT NULL, source TEXT NOT NULL DEFAULT 'manual', "
                    + "description TEXT NOT NULL DEFAULT '', prompt TEXT NOT NULL, "
                    + "tools TEXT ARRAY NOT NULL, model_role TEXT NOT NULL DEFAULT 'main', "
                    + "is_active BOOLEAN NOT NULL DEFAULT TRUE, tenant_id TEXT, "
                    + "package_dir TEXT, package_file_count INTEGER, triggers TEXT ARRAY, "
                    + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                    + "updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())");
            jdbc.update("INSERT INTO agent_skills (id, name, source, description, prompt, tools, is_active) "
                    + "VALUES ('i1', 'live-skill', 'manual', '在线描述', '在线提示正文', ARRAY['*'], TRUE)");
            DaAgentSkillStore store = new DaAgentSkillStore(dataSource);
            DaSkillMaterializer materializer = new DaSkillMaterializer(root, store);

            DaSkillMaterializer.ReconcileReport rebuilt = materializer.reconcileNames(List.of("live-skill"));

            assertThat(rebuilt.rebuilt()).isEqualTo(1);
            assertThat(Files.readString(root.resolve("live-skill/SKILL.md")))
                    .contains("在线描述").contains("在线提示正文");
            assertThat(Files.readString(root.resolve("live-skill/.da-materialized")))
                    .isEqualTo("live-skill\tmanual");

            jdbc.update("UPDATE agent_skills SET is_active = FALSE, updated_at = now() WHERE name = 'live-skill'");
            DaSkillMaterializer.ReconcileReport removed = materializer.reconcileNames(List.of("live-skill"));

            assertThat(removed.removed()).isEqualTo(1);
            assertThat(root.resolve("live-skill")).doesNotExist();
        } finally {
            jdbc.execute("DROP ALL OBJECTS");
        }
    }
}
