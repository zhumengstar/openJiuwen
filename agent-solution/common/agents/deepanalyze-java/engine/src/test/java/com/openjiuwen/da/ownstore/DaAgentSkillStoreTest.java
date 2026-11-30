/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.ownstore;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * agent_skills 仓储的技能名生命周期查询测试。
 *
 * @since 0.1.4
 */
class DaAgentSkillStoreTest {
    @Test
    void findAllNames_includesActiveAndInactiveRows() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        String databaseName = "skill-store-names-" + java.util.UUID.randomUUID();
        dataSource.setUrl("jdbc:h2:mem:" + databaseName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        try {
            jdbc.execute("CREATE TABLE agent_skills (name TEXT, is_active BOOLEAN)");
            jdbc.update("INSERT INTO agent_skills VALUES ('active-skill', true), ('disabled-skill', false)");

            java.util.Set<String> names = new DaAgentSkillStore(dataSource).findAllNames();

            assertThat(names).containsExactlyInAnyOrder("active-skill", "disabled-skill");
        } finally {
            jdbc.execute("DROP ALL OBJECTS");
        }
    }
}
