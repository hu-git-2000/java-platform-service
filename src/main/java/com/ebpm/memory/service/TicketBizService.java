package com.ebpm.memory.service;

import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.MemoryDtos.*;
import com.ebpm.memory.model.UserContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
public class TicketBizService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public TicketBizService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * 实时查工单：强制拼接 dept IN (当前用户的 allowedDepts)，彻底封死记忆越权！
     */
    public List<BizTicketView> queryTickets(TicketQueryRequest req) {
        UserContext ctx = UserContextHolder.get();
        List<String> allowedDepts = ctx.allowedDepts();
        if (allowedDepts == null || allowedDepts.isEmpty()) {
            return List.of(); // 失败关闭：没配权限一律一条都不给
        }

        StringBuilder sql = new StringBuilder(
                "SELECT ticket_id, flow_id, stage_name, dept, owner_name, overdue_days, status " +
                        "FROM biz_ticket WHERE dept IN ("
        );
        sql.append(String.join(",", Collections.nCopies(allowedDepts.size(), "?"))).append(")");

        List<Object> params = new ArrayList<>(allowedDepts);

        if (req != null) {
            if (req.flowId() != null && !req.flowId().isBlank()) {
                sql.append(" AND flow_id = ?");
                params.add(req.flowId().trim());
            }
            if (req.stageName() != null && !req.stageName().isBlank()) {
                sql.append(" AND stage_name = ?");
                params.add(req.stageName().trim());
            }
            if (req.status() != null && !req.status().isBlank()) {
                sql.append(" AND status = ?");
                params.add(req.status().trim());
            }
            if (req.ticketIds() != null && !req.ticketIds().isEmpty()) {
                sql.append(" AND ticket_id IN (")
                        .append(String.join(",", Collections.nCopies(req.ticketIds().size(), "?")))
                        .append(")");
                params.addAll(req.ticketIds());
            }
        }

        int limit = (req != null && req.limit() != null && req.limit() > 0) ? Math.min(req.limit(), 50) : 20;
        sql.append(" ORDER BY overdue_days DESC, ticket_id ASC LIMIT ?");
        params.add(limit);

        return jdbcTemplate.query(
                sql.toString(),
                (rs, rowNum) -> new BizTicketView(
                        rs.getString("ticket_id"),
                        rs.getString("flow_id"),
                        rs.getString("stage_name"),
                        rs.getString("dept"),
                        rs.getString("owner_name"),
                        rs.getInt("overdue_days"),
                        rs.getString("status")
                ),
                params.toArray()
        );
    }

    /**
     * ⑤ 企业知识层只读查询（个人记忆无法改写公司流程规范）
     */
    public List<FlowKnowledgeView> getFlowKnowledge(String flowId) {
        String sql = (flowId == null || flowId.isBlank())
                ? "SELECT flow_id, flow_name, stages_json, overdue_rule FROM biz_flow_def ORDER BY flow_id"
                : "SELECT flow_id, flow_name, stages_json, overdue_rule FROM biz_flow_def WHERE flow_id = ?";

        Object[] args = (flowId == null || flowId.isBlank()) ? new Object[0] : new Object[]{flowId.trim()};
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            List<String> stages = objectMapper.readValue(
                    rs.getString("stages_json"),
                    new TypeReference<List<String>>() {}
            );
            return new FlowKnowledgeView(
                    rs.getString("flow_id"),
                    rs.getString("flow_name"),
                    stages,
                    rs.getString("overdue_rule")
            );
        }, args);
    }
}