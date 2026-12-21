package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.v2.gateway.TicketGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 能力登记表与当前轮次允许能力裁决器：
 * 解析数据库 capability 表中的 intent、source_id、allowed_fields、allowed_metrics 与 freshness_limit_sec，
 * 并在运行时结合数据源可用性、用户部门权限与对话模式生成有效策略。
 */
@Service
public class CapabilityRegistry {

    public record CapabilityPolicy(
            String intent,
            String sourceId,
            Set<String> allowedFields,
            Set<String> allowedMetrics,
            int freshnessLimitSec
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final TicketGateway ticketGateway;
    private final EbpmProperties properties;
    private final ObjectMapper objectMapper;

    public CapabilityRegistry(
            JdbcTemplate jdbcTemplate,
            TicketGateway ticketGateway,
            EbpmProperties properties) {
        this(jdbcTemplate, ticketGateway, properties, new ObjectMapper());
    }

    @Autowired
    public CapabilityRegistry(
            JdbcTemplate jdbcTemplate,
            TicketGateway ticketGateway,
            EbpmProperties properties,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.ticketGateway = ticketGateway;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public List<String> resolveCapabilities(UserContext actor, String mode) {
        return new ArrayList<>(resolvePolicies(actor, mode).keySet());
    }

    public Map<String, CapabilityPolicy> resolvePolicies(UserContext actor, String mode) {
        if ("PRIVATE".equals(mode)
                && (!properties.getPrivateMode().isEnabled() || !properties.getPrivateMode().isBizZeroRetentionVerified())) {
            return Map.of();
        }

        Map<String, CapabilityPolicy> enabled = new LinkedHashMap<>();
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.capability')", String.class);
        if (reg != null) {
            List<CapabilityRow> rows = jdbcTemplate.query(
                    """
                    SELECT intent, source_id, allowed_fields::text AS fields_json,
                           allowed_metrics::text AS metrics_json, freshness_limit_sec
                    FROM memory_v2.capability
                    WHERE enabled = TRUE
                    ORDER BY intent
                    """,
                    (rs, rowNum) -> new CapabilityRow(
                            rs.getString("intent"),
                            rs.getString("source_id"),
                            rs.getString("fields_json"),
                            rs.getString("metrics_json"),
                            rs.getInt("freshness_limit_sec")
                    )
            );
            for (CapabilityRow row : rows) {
                if (isRowAllowed(row, actor, mode)) {
                    Set<String> fields = parseStringSet(row.fieldsJson());
                    Set<String> metrics = parseStringSet(row.metricsJson());
                    enabled.put(row.intent(), new CapabilityPolicy(
                            row.intent(), row.sourceId(), fields, metrics, row.freshnessLimitSec()
                    ));
                }
            }
        }
        return enabled;
    }

    public boolean isTicketQueryCapable(UserContext actor, String mode, String metric) {
        String requiredIntent = "COUNT".equals(metric) ? "tickets.count" : "tickets.list";
        return resolveCapabilities(actor, mode).contains(requiredIntent);
    }

    private Set<String> parseStringSet(String json) {
        if (json == null || json.isBlank()) {
            return Set.of();
        }
        try {
            List<String> list = objectMapper.readValue(json, new TypeReference<>() {});
            return new LinkedHashSet<>(list);
        } catch (Exception ignored) {
            return Set.of();
        }
    }

    private boolean isRowAllowed(CapabilityRow row, UserContext actor, String mode) {
        String intent = row.intent();
        if (intent.startsWith("tickets.")) {
            if (!ticketGateway.isAvailable() || !ticketGateway.sourceType().equalsIgnoreCase(row.sourceId())) {
                return false;
            }
            if (actor.allowedDepts() == null || actor.allowedDepts().isEmpty()) {
                return false;
            }
            return !"PRIVATE".equals(mode)
                    || (properties.getPrivateMode().isEnabled() && properties.getPrivateMode().isBizZeroRetentionVerified());
        }
        if ("flow.read".equals(intent)) {
            return ticketGateway.isAvailable() && ticketGateway.sourceType().equalsIgnoreCase(row.sourceId());
        }
        if ("memory.propose".equals(intent)) {
            return "NORMAL".equals(mode);
        }
        if (intent.startsWith("memory.")) {
            return !"PRIVATE".equals(mode);
        }
        return false;
    }

    private record CapabilityRow(
            String intent,
            String sourceId,
            String fieldsJson,
            String metricsJson,
            int freshnessLimitSec
    ) {}
}
