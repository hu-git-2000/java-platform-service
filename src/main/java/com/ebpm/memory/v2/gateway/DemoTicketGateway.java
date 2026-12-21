package com.ebpm.memory.v2.gateway;

import com.ebpm.memory.v2.model.V2Dtos.TicketRowDto;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 隔离演示业务网关：仅在 ebpm.demo.enabled=true 时注册。
 * 使用 PostgreSQL REPEATABLE_READ 只读事务保证 total 与 rows 来自同一一致性快照。
 */
@Service
@ConditionalOnProperty(name = "ebpm.demo.enabled", havingValue = "true")
public class DemoTicketGateway implements TicketGateway {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public DemoTicketGateway(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String sourceType() {
        return "DEMO";
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TicketQueryResult query(TicketQueryCriteria criteria) {
        OffsetDateTime asOf = OffsetDateTime.now(criteria.clock().withZone(criteria.tenantZoneId()));
        if (criteria.allowedDepts() == null || criteria.allowedDepts().isEmpty()) {
            return new TicketQueryResult(
                    QueryOutcome.NO_PERMISSION, sourceType(), "demo-v1", asOf,
                    null, List.of(), "NO_PERMISSION", "当前用户无授权部门权限"
            );
        }

        StringBuilder where = new StringBuilder(" WHERE tenant_id = ? AND dept IN (");
        where.append(String.join(",", Collections.nCopies(criteria.allowedDepts().size(), "?"))).append(")");
        List<Object> params = new ArrayList<>();
        params.add(criteria.tenantId());
        params.addAll(criteria.allowedDepts());

        if (criteria.flowId() != null && !criteria.flowId().isBlank()) {
            where.append(" AND flow_id = ?");
            params.add(criteria.flowId().trim());
        }
        if (criteria.stageId() != null && !criteria.stageId().isBlank()) {
            where.append(" AND stage_name = ?");
            params.add(criteria.stageId().trim());
        }
        if (criteria.status() != null && !criteria.status().isBlank()) {
            where.append(" AND status = ?");
            params.add(criteria.status().trim());
        }
        if (criteria.ticketIds() != null && !criteria.ticketIds().isEmpty()) {
            where.append(" AND ticket_id IN (")
                    .append(String.join(",", Collections.nCopies(criteria.ticketIds().size(), "?")))
                    .append(")");
            params.addAll(criteria.ticketIds());
        }

        if (criteria.period() != null && !criteria.period().isBlank() && !"ALL".equals(criteria.period())) {
            String dateColumn = switch (criteria.dateField() == null ? "CREATED_AT" : criteria.dateField()) {
                case "CREATED_AT" -> "created_at";
                case "DUE_AT" -> "due_at";
                case "CLOSED_AT" -> "closed_at";
                default -> null;
            };
            if (dateColumn == null) {
                return new TicketQueryResult(
                        QueryOutcome.UNSUPPORTED_TIME_FILTER, sourceType(), "demo-v1", asOf,
                        null, List.of(), "UNSUPPORTED_TIME_FILTER", "不支持的时间字段"
                );
            }
            if (!columnExists("biz_ticket", dateColumn)) {
                return new TicketQueryResult(
                        QueryOutcome.UNSUPPORTED_TIME_FILTER, sourceType(), "demo-v1", asOf,
                        null, List.of(), "UNSUPPORTED_TIME_FILTER", "数据源缺少对应业务时间字段: " + dateColumn
                );
            }

            Instant[] window = resolvePeriodWindow(criteria);
            if (window == null) {
                return new TicketQueryResult(
                        QueryOutcome.UNSUPPORTED_TIME_FILTER, sourceType(), "demo-v1", asOf,
                        null, List.of(), "UNSUPPORTED_TIME_FILTER", "不支持的时间周期: " + criteria.period()
                );
            }
            where.append(" AND ").append(dateColumn).append(" >= ? AND ").append(dateColumn).append(" < ?");
            params.add(Timestamp.from(window[0]));
            params.add(Timestamp.from(window[1]));
        }

        String countSql = "SELECT COUNT(*) FROM biz_ticket" + where;
        Integer totalObj = jdbcTemplate.queryForObject(countSql, Integer.class, params.toArray());
        int total = totalObj == null ? 0 : totalObj;

        String ruleVersion = resolveRuleVersion(criteria.tenantId(), criteria.flowId());
        if (total == 0) {
            return new TicketQueryResult(
                    QueryOutcome.EMPTY, sourceType(), ruleVersion, asOf,
                    0, List.of(), null, null
            );
        }

        if ("COUNT".equals(criteria.metric())) {
            return new TicketQueryResult(
                    QueryOutcome.OK, sourceType(), ruleVersion, asOf,
                    total, List.of(), null, null
            );
        }

        int safeLimit = criteria.limit() == null ? 20 : Math.max(1, Math.min(criteria.limit(), 50));
        List<Object> rowParams = new ArrayList<>(params);
        rowParams.add(safeLimit);

        String dueAtExpr = columnExists("biz_ticket", "due_at") ? "due_at" : "NULL::timestamptz AS due_at";
        String rowSql = "SELECT ticket_id, flow_id, stage_name, owner_name, overdue_days, status, " + dueAtExpr +
                " FROM biz_ticket" + where + " ORDER BY overdue_days DESC NULLS LAST, ticket_id ASC LIMIT ?";

        List<TicketRowDto> rows = jdbcTemplate.query(rowSql, (rs, rowNum) -> {
            Timestamp dueTs = rs.getTimestamp("due_at");
            String dueIso = dueTs != null
                    ? OffsetDateTime.ofInstant(dueTs.toInstant(), ZoneOffset.UTC)
                    .atZoneSameInstant(criteria.tenantZoneId()).toOffsetDateTime().toString()
                    : null;
            int overdueRaw = rs.getInt("overdue_days");
            Integer overdueDays = rs.wasNull() ? null : Math.max(0, overdueRaw);
            return new TicketRowDto(
                    rs.getString("ticket_id"),
                    rs.getString("flow_id"),
                    rs.getString("stage_name"),
                    rs.getString("status"),
                    overdueDays,
                    rs.getString("owner_name"),
                    dueIso
            );
        }, rowParams.toArray());

        return new TicketQueryResult(
                QueryOutcome.OK, sourceType(), ruleVersion, asOf,
                total, rows, null, null
        );
    }

    @Override
    @Transactional(readOnly = true)
    public List<FlowCatalogEntry> findFlows(String tenantId, String flowId, String nameQuery) {
        StringBuilder sql = new StringBuilder(
                "SELECT flow_id, flow_name, stages_json::text AS stages_text, overdue_rule, " +
                        "COALESCE(rule_version, 'demo-v1') AS rule_version, " +
                        "COALESCE(supported_date_fields, 'CREATED_AT,DUE_AT,CLOSED_AT') AS date_fields " +
                        "FROM biz_flow_def WHERE tenant_id = ?"
        );
        List<Object> params = new ArrayList<>();
        params.add(tenantId);

        if (flowId != null && !flowId.isBlank()) {
            sql.append(" AND flow_id = ?");
            params.add(flowId.trim());
        } else if (nameQuery != null && !nameQuery.isBlank()) {
            String escaped = escapeLike(nameQuery.trim());
            sql.append(" AND flow_name ILIKE ? ESCAPE '\\'");
            params.add("%" + escaped + "%");
        }
        sql.append(" ORDER BY flow_id ASC");

        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> {
            List<String> stages = objectMapper.readValue(rs.getString("stages_text"), new TypeReference<>() {});
            Set<String> dateFields = Arrays.stream(rs.getString("date_fields").split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toSet());
            return new FlowCatalogEntry(
                    rs.getString("flow_id"),
                    rs.getString("flow_name"),
                    stages,
                    rs.getString("overdue_rule"),
                    rs.getString("rule_version"),
                    300,
                    dateFields
            );
        }, params.toArray());
    }

    private String resolveRuleVersion(String tenantId, String flowId) {
        if (flowId == null || flowId.isBlank()) {
            return "demo-v1";
        }
        List<String> list = jdbcTemplate.query(
                "SELECT COALESCE(rule_version, 'demo-v1') FROM biz_flow_def WHERE tenant_id = ? AND flow_id = ?",
                (rs, rowNum) -> rs.getString(1),
                tenantId, flowId.trim()
        );
        return list.isEmpty() ? "demo-v1" : list.getFirst();
    }

    private boolean columnExists(String tableName, String columnName) {
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ? AND column_name = ?",
                Integer.class, tableName, columnName
        );
        return cnt != null && cnt > 0;
    }

    private static Instant[] resolvePeriodWindow(TicketQueryCriteria criteria) {
        ZonedDateTime nowZoned = ZonedDateTime.now(criteria.clock().withZone(criteria.tenantZoneId()));
        LocalDate today = nowZoned.toLocalDate();
        if ("CURRENT_MONTH".equals(criteria.period())) {
            LocalDate start = today.withDayOfMonth(1);
            LocalDate end = start.plusMonths(1);
            return new Instant[]{
                    start.atStartOfDay(criteria.tenantZoneId()).toInstant(),
                    end.atStartOfDay(criteria.tenantZoneId()).toInstant()
            };
        }
        if ("CURRENT_QUARTER".equals(criteria.period())) {
            int qStartMonth = ((today.getMonthValue() - 1) / 3) * 3 + 1;
            LocalDate start = LocalDate.of(today.getYear(), qStartMonth, 1);
            LocalDate end = start.plusMonths(3);
            return new Instant[]{
                    start.atStartOfDay(criteria.tenantZoneId()).toInstant(),
                    end.atStartOfDay(criteria.tenantZoneId()).toInstant()
            };
        }
        return null;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
