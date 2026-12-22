package com.ebpm.memory.controller;

import com.ebpm.memory.config.EbpmProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 系统健康检查与构建元信息接口（不暴露密钥、数据库连接串或用户业务数据）。
 */
@RestController
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final EbpmProperties properties;
    private final BuildProperties buildProperties;

    public HealthController(
            JdbcTemplate jdbcTemplate,
            EbpmProperties properties,
            ObjectProvider<BuildProperties> buildPropertiesProvider) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
        this.buildProperties = buildPropertiesProvider.getIfAvailable();
    }

    @GetMapping("/api/health")
    public Map<String, Object> health() {
        jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        boolean v2SchemaReady = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.turn')", String.class) != null;
        if (properties.isProdMode()) {
            Map<String, Object> minimal = new LinkedHashMap<>();
            minimal.put("status", "UP");
            minimal.put("v2SchemaReady", v2SchemaReady);
            return minimal;
        }

        Integer users = safeCount("sys_user");
        Integer flows = safeCount("biz_flow_def");
        Integer tickets = safeCount("biz_ticket");
        boolean schemaReady = users != null && flows != null && tickets != null;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("database", "PostgreSQL");
        body.put("schemaReady", schemaReady);
        body.put("v2SchemaReady", v2SchemaReady);
        body.put("appMode", properties.isProdMode() ? "PROD" : "DEMO");
        body.put("demoEnabled", properties.getDemo().isEnabled());
        body.put("authMode", properties.getAuth().getMode());
        body.put("allowDevHeader", properties.getAuth().isAllowDevHeader());
        body.put("allowClientLlmOverride", properties.getLlm().isAllowClientOverride());
        body.put("vectorEnabled", properties.getRetrieval().isVectorEnabled());
        body.put("users", users != null ? users : 0);
        body.put("flows", flows != null ? flows : 0);
        body.put("tickets", tickets != null ? tickets : 0);
        body.put("buildArtifact", buildProperties != null ? buildProperties.getArtifact() : "java-platform-service");
        body.put("buildVersion", buildProperties != null ? buildProperties.getVersion() : "dev");
        body.put("buildTime", buildProperties != null && buildProperties.getTime() != null
                ? buildProperties.getTime().toString() : "unpacked");
        return body;
    }

    private Integer safeCount(String tableName) {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass(?)", String.class, tableName);
        if (reg == null) {
            return null;
        }
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + tableName, Integer.class);
    }
}
