package com.ebpm.memory.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * 仅在 ebpm.demo.enabled=true 时装配的隔离演示工单操作服务。
 * 生产环境不会注册该 Bean，也不提供演示重置或模拟办结能力。
 */
@Service
@ConditionalOnProperty(name = "ebpm.demo.enabled", havingValue = "true")
public class DemoTicketService {

    private static final List<String> DEMO_TICKET_IDS = List.of(
            "JG-001", "JG-002", "JG-003", "JG-004", "JG-005",
            "JG-006", "JG-007", "JG-008", "JG-009", "JG-010",
            "CG-001", "CG-002"
    );

    private final JdbcTemplate jdbcTemplate;

    public DemoTicketService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<Map<String, String>> listDemoUsers() {
        return jdbcTemplate.query(
                "SELECT user_id, display_name FROM sys_user ORDER BY user_id",
                (rs, rowNum) -> Map.of(
                        "userId", rs.getString("user_id"),
                        "displayName", rs.getString("display_name")
                )
        );
    }

    /**
     * 演示环境辅助：模拟办结最先滞后的 N 条 P02 演示工单。
     */
    @Transactional
    public int simulateCompleteP02(int count) {
        int safeCount = Math.max(1, Math.min(count, 10));
        String setClosed = hasClosedAtColumn() ? ", closed_at = CURRENT_TIMESTAMP" : "";
        return jdbcTemplate.update(
                "UPDATE biz_ticket SET status = 'DONE'" + setClosed + ", updated_at = CURRENT_TIMESTAMP " +
                        "WHERE ticket_id IN (" +
                        "    SELECT ticket_id FROM biz_ticket " +
                        "    WHERE flow_id = 'P02' AND status = 'OPEN' AND ticket_id LIKE 'JG-%' " +
                        "    ORDER BY overdue_days ASC, ticket_id ASC " +
                        "    LIMIT ?" +
                        ")",
                safeCount
        );
    }

    /**
     * 仅重置已知预置演示工单为 OPEN，禁止无条件更新整张业务工单表。
     */
    @Transactional
    public int resetAllDemoTickets() {
        String placeholders = String.join(",", DEMO_TICKET_IDS.stream().map(ignored -> "?").toList());
        String clearClosed = hasClosedAtColumn() ? ", closed_at = NULL" : "";
        return jdbcTemplate.update(
                "UPDATE biz_ticket SET status = 'OPEN'" + clearClosed + ", updated_at = CURRENT_TIMESTAMP WHERE ticket_id IN (" + placeholders + ")",
                DEMO_TICKET_IDS.toArray()
        );
    }

    public List<Map<String, Object>> listAuthorizedDemoTickets(String tenantId, List<String> allowedDepts, String status) {
        if (tenantId == null || tenantId.isBlank() || allowedDepts == null || allowedDepts.isEmpty()) {
            return List.of();
        }
        String tenantClause = hasTenantIdColumn() ? "tenant_id = ? AND " : "";
        String placeholders = String.join(",", allowedDepts.stream().map(ignored -> "?").toList());
        StringBuilder sql = new StringBuilder(
                "SELECT ticket_id, flow_id, stage_name, dept, owner_name, overdue_days, status FROM biz_ticket WHERE "
                        + tenantClause + "dept IN (" + placeholders + ")"
        );
        List<Object> params = new java.util.ArrayList<>();
        if (hasTenantIdColumn()) {
            params.add(tenantId);
        }
        params.addAll(allowedDepts);
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            params.add(status.trim());
        }
        sql.append(" ORDER BY overdue_days DESC, ticket_id ASC");
        return jdbcTemplate.query(
                sql.toString(),
                (rs, rowNum) -> Map.of(
                        "ticketId", rs.getString("ticket_id"),
                        "flowId", rs.getString("flow_id"),
                        "stageName", rs.getString("stage_name"),
                        "dept", rs.getString("dept"),
                        "ownerName", rs.getString("owner_name"),
                        "overdueDays", rs.getInt("overdue_days"),
                        "status", rs.getString("status")
                ),
                params.toArray()
        );
    }

    private boolean hasClosedAtColumn() {
        return columnExists("closed_at");
    }

    private boolean hasTenantIdColumn() {
        return columnExists("tenant_id");
    }

    private boolean columnExists(String columnName) {
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'biz_ticket' AND column_name = ?",
                Integer.class, columnName
        );
        return cnt != null && cnt > 0;
    }
}
