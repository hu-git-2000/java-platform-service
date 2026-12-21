package com.ebpm.memory.service;

import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.SessionDtos.*;
import com.ebpm.memory.model.UserContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;
import java.util.Map;

@Service
public class SessionService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public SessionService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * 加载会话（不存在则自动为当前用户创建；若存在但归属别人则直接 403 拦截）
     */
    @Transactional
    public SessionLoadResult loadOrCreateSession(String sessionId, String suggestedTitle) {
        UserContext ctx = UserContextHolder.get();
        String sid = (sessionId == null || sessionId.isBlank()) ? "sess_default" : sessionId.trim();

        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT session_id, tenant_id, user_id, title, working_state_json::text AS working_state_text, " +
                        "rolling_summary, is_archived FROM agent_session WHERE session_id = ?",
                sid
        );

        String title;
        WorkingStateDto workingState;
        String rollingSummary;
        boolean isArchived;

        if (existing.isEmpty()) {
            title = formatTitle(suggestedTitle);
            jdbcTemplate.update(
                    "INSERT INTO agent_session (session_id, tenant_id, user_id, title) VALUES (?, ?, ?, ?)",
                    sid, ctx.tenantId(), ctx.userId(), title
            );
            workingState = new WorkingStateDto(List.of(), Map.of());
            rollingSummary = "";
            isArchived = false;
        } else {
            Map<String, Object> row = existing.getFirst();
            if (!ctx.tenantId().equals(row.get("tenant_id")) || !ctx.userId().equals(row.get("user_id"))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问其他用户的会话: " + sid);
            }
            title = String.valueOf(row.get("title"));
            String wsJson = String.valueOf(row.get("working_state_text"));
            workingState = objectMapper.readValue(wsJson, WorkingStateDto.class);
            rollingSummary = row.get("rolling_summary") == null ? "" : String.valueOf(row.get("rolling_summary"));
            isArchived = Boolean.TRUE.equals(row.get("is_archived"));
        }

        List<SessionMessageDto> allMessages = jdbcTemplate.query(
                """
                SELECT id, role, content, is_summarized, created_at
                FROM agent_message
                WHERE session_id = ?
                ORDER BY id ASC
                """,
                (rs, rowNum) -> new SessionMessageDto(
                        rs.getLong("id"),
                        rs.getString("role"),
                        rs.getString("content"),
                        rs.getBoolean("is_summarized"),
                        rs.getTimestamp("created_at")
                ),
                sid
        );

        List<SessionMessageDto> unsummarized = allMessages.stream()
                .filter(m -> !m.isSummarized())
                .toList();

        return new SessionLoadResult(sid, title, workingState, rollingSummary, isArchived, unsummarized, allMessages);
    }

    /**
     * 闭环落盘：保存本轮对话 + 更新短期工作状态 + 写入新蒸馏的滚动摘要并标记旧消息已压缩
     */
    @Transactional
    public void commitTurn(SessionCommitRequest req) {
        UserContext ctx = UserContextHolder.get();
        String sid = req.sessionId().trim();

        // 再次核验会话归属当前登录人
        Integer owned = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM agent_session WHERE session_id = ? AND tenant_id = ? AND user_id = ?",
                Integer.class, sid, ctx.tenantId(), ctx.userId()
        );
        if (owned == null || owned == 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "会话不存在或无权提交: " + sid);
        }

        // 1. 写入本轮一问一答
        if (req.userMessage() != null && !req.userMessage().isBlank()) {
            jdbcTemplate.update(
                    "INSERT INTO agent_message (session_id, role, content, is_summarized) VALUES (?, 'user', ?, FALSE)",
                    sid, req.userMessage()
            );
        }
        if (req.assistantMessage() != null && !req.assistantMessage().isBlank()) {
            jdbcTemplate.update(
                    "INSERT INTO agent_message (session_id, role, content, is_summarized) VALUES (?, 'assistant', ?, FALSE)",
                    sid, req.assistantMessage()
            );
        }

        // 2. 把已被蒸馏进摘要的老消息标为 is_summarized = TRUE（聊天框仍可看原文，但不重复喂给大模型）
        if (req.summarizedMessageIds() != null && !req.summarizedMessageIds().isEmpty()) {
            List<Long> ids = req.summarizedMessageIds();
            String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
            Object[] args = new Object[ids.size() + 1];
            args[0] = sid;
            for (int i = 0; i < ids.size(); i++) {
                args[i + 1] = ids.get(i);
            }
            jdbcTemplate.update(
                    "UPDATE agent_message SET is_summarized = TRUE WHERE session_id = ? AND id IN (" + placeholders + ")",
                    args
            );
        }

        // 3. 更新短期焦点工单与滚动摘要
        WorkingStateDto ws = req.workingState() != null
                ? req.workingState()
                : new WorkingStateDto(List.of(), Map.of());
        String wsJson = objectMapper.writeValueAsString(ws);

        if (req.newRollingSummary() != null) {
            jdbcTemplate.update(
                    """
                    UPDATE agent_session
                    SET working_state_json = CAST(? AS jsonb),
                        rolling_summary = ?,
                        title = CASE WHEN title = '新对话' AND ? <> '' THEN ? ELSE title END,
                        updated_at = CURRENT_TIMESTAMP
                    WHERE session_id = ? AND tenant_id = ? AND user_id = ?
                    """,
                    wsJson, req.newRollingSummary(),
                    safeStr(req.title()), formatTitle(req.title()),
                    sid, ctx.tenantId(), ctx.userId()
            );
        } else {
            jdbcTemplate.update(
                    """
                    UPDATE agent_session
                    SET working_state_json = CAST(? AS jsonb),
                        title = CASE WHEN title = '新对话' AND ? <> '' THEN ? ELSE title END,
                        updated_at = CURRENT_TIMESTAMP
                    WHERE session_id = ? AND tenant_id = ? AND user_id = ?
                    """,
                    wsJson,
                    safeStr(req.title()), formatTitle(req.title()),
                    sid, ctx.tenantId(), ctx.userId()
            );
        }
    }

    public List<SessionSummaryView> listMySessions() {
        UserContext ctx = UserContextHolder.get();
        return jdbcTemplate.query(
                """
                SELECT session_id, title, working_state_json::text AS working_state_text,
                       rolling_summary, is_archived, updated_at
                FROM agent_session
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY updated_at DESC
                LIMIT 30
                """,
                (rs, rowNum) -> {
                    WorkingStateDto ws = objectMapper.readValue(
                            rs.getString("working_state_text"), WorkingStateDto.class);
                    return new SessionSummaryView(
                            rs.getString("session_id"),
                            rs.getString("title"),
                            ws,
                            rs.getString("rolling_summary"),
                            rs.getBoolean("is_archived"),
                            rs.getTimestamp("updated_at")
                    );
                },
                ctx.tenantId(), ctx.userId()
        );
    }

    @Transactional
    public void archiveSession(String sessionId, boolean archived) {
        UserContext ctx = UserContextHolder.get();
        int updated = jdbcTemplate.update(
                "UPDATE agent_session SET is_archived = ?, updated_at = CURRENT_TIMESTAMP " +
                        "WHERE session_id = ? AND tenant_id = ? AND user_id = ?",
                archived, sessionId.trim(), ctx.tenantId(), ctx.userId()
        );
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在: " + sessionId);
        }
    }

    private String formatTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return "新对话";
        }
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 28 ? trimmed.substring(0, 28) + "..." : trimmed;
    }

    private String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}