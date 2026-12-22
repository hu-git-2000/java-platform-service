package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import jakarta.annotation.PostConstruct;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.util.List;

/**
 * V2 受控空库建表服务：仅在 ebpm.v2.schema.auto-migrate=true 时执行 memory_v2 DDL（V201-V203）；
 * 仅在 demo.enabled=true 时额外执行 V299 演示源适配与演示能力登记。
 */
@Service
public class V2SchemaMigrationService {

    private record MigrationStep(String version, String description, String location) {}

    private static final List<MigrationStep> CORE_STEPS = List.of(
            new MigrationStep("V201", "memory_v2 core schema, subject, session, turn", "db/v2/V201__core_schema_session_turn.sql"),
            new MigrationStep("V202", "memory_v2 messages, summaries, memory, proposals, jobs", "db/v2/V202__messages_memory_proposal_jobs.sql"),
            new MigrationStep("V203", "memory_v2 capability, evidence, request_receipt, audit", "db/v2/V203__capability_evidence_audit.sql"),
            new MigrationStep("V204", "memory_v2 shared ops write freeze table", "db/v2/V204__ops_write_freeze.sql"),
            new MigrationStep("V205", "memory_v2 encrypted text columns and shared rate limit tables", "db/v2/V205__encrypted_text_and_shared_rate_limit.sql")
    );

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final EbpmProperties properties;

    public V2SchemaMigrationService(DataSource dataSource, JdbcTemplate jdbcTemplate, EbpmProperties properties) {
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
    }

    @PostConstruct
    public void autoMigrateIfEnabled() {
        if (properties.getV2().getSchema().isAutoMigrate()) {
            migrate();
        }
    }

    public synchronized void migrate() {
        for (MigrationStep step : CORE_STEPS) {
            applyIfNeeded(step);
        }
        if (properties.getDemo().isEnabled()) {
            applyIfNeeded(new MigrationStep(
                    "V299_DEMO",
                    "demo ticket date fields, subject sync and demo capabilities",
                    "db/v2/demo/V299__demo_source_and_capabilities.sql"
            ));
            applyIfNeeded(new MigrationStep(
                    "V300_DEMO",
                    "ensure demo biz_ticket.overdue_days is nullable without default 0",
                    "db/v2/demo/V300__nullable_overdue_days.sql"
            ));
        }
    }

    private void applyIfNeeded(MigrationStep step) {
        if (isApplied(step.version())) {
            return;
        }
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.addScript(new ClassPathResource(step.location()));
        populator.setSqlScriptEncoding("UTF-8");
        populator.execute(dataSource);
        jdbcTemplate.update(
                "INSERT INTO memory_v2.schema_migration (version, description) VALUES (?, ?) ON CONFLICT (version) DO NOTHING",
                step.version(), step.description()
        );
    }

    private boolean isApplied(String version) {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.schema_migration')", String.class);
        if (reg == null) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM memory_v2.schema_migration WHERE version = ?",
                Integer.class, version
        );
        return count != null && count > 0;
    }
}
