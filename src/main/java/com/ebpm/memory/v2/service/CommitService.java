package com.ebpm.memory.v2.service;

import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.engine.MemoryEngineModels.MemoryUsageRef;
import com.ebpm.memory.v2.engine.MemoryEngineModels.TurnContext;
import com.ebpm.memory.v2.engine.MemoryEngineModels.TurnDelta;
import com.ebpm.memory.v2.engine.MemoryKeyNormalizer;
import com.ebpm.memory.v2.model.V2Dtos.EvidenceDto;
import com.ebpm.memory.v2.model.V2Dtos.ProposalDto;
import com.ebpm.memory.v2.model.V2Dtos.ResultDto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * 事务 B（单事务提交服务）：
 * 在提交前再次锁行并复核 turn.state=='RUNNING'、attempt 代次、session.version、权限版本与引用版本，
 * 同一事务原子写入两条连续消息、working_state、evidence、proposal、使用记录与终态，失败时全回滚。
 */
@Service
public class CommitService {

    private final JdbcTemplate jdbcTemplate;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;

    public CommitService(JdbcTemplate jdbcTemplate, CipherService cipherService, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public boolean commitSuccess(
            TurnContext ctx,
            int claimedAttempt,
            TurnDelta delta) {
        List<TurnRowLock> turns = jdbcTemplate.query(
                """
                SELECT state, attempt, expected_version,
                       (lease_until IS NOT NULL AND lease_until > CURRENT_TIMESTAMP) AS lease_valid,
                       (deadline > CURRENT_TIMESTAMP) AS within_deadline
                FROM memory_v2.turn
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new TurnRowLock(
                        rs.getString("state"),
                        rs.getInt("attempt"),
                        rs.getInt("expected_version"),
                        rs.getBoolean("lease_valid"),
                        rs.getBoolean("within_deadline")
                ),
                ctx.turnId(), ctx.tenantId(), ctx.userId()
        );
        if (turns.isEmpty()) {
            return false;
        }
        TurnRowLock turn = turns.getFirst();
        if (!"RUNNING".equals(turn.state()) || turn.attempt() != claimedAttempt) {
            // 已被取消或被新租约接管，丢弃迟到提交
            return false;
        }
        if (!turn.withinDeadline()) {
            markFailedLocked(ctx, "TURN_TIMEOUT", "轮次处理超过整轮时间预算，已放弃提交", true);
            return false;
        }
        if (!turn.leaseValid()) {
            // 租约已过期且可能正等待接管，禁止再写入终态与可见消息
            return false;
        }

        List<SessionRowLock> sessions = jdbcTemplate.query(
                "SELECT version, last_seq, active_turn_id, title FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ? FOR UPDATE",
                (rs, rowNum) -> new SessionRowLock(
                        rs.getInt("version"),
                        rs.getInt("last_seq"),
                        rs.getObject("active_turn_id", UUID.class),
                        rs.getString("title")
                ),
                ctx.tenantId(), ctx.userId(), ctx.sessionId()
        );
        if (sessions.isEmpty()) {
            return false;
        }
        SessionRowLock session = sessions.getFirst();
        if (!ctx.turnId().equals(session.activeTurnId()) || session.version() != turn.expectedVersion()) {
            return false;
        }

        // 二次核验当前权限版本是否未发生变化且仍有可见权限
        List<Long> permVers = jdbcTemplate.query(
                "SELECT permission_version FROM memory_v2.subject_principal WHERE tenant_id = ? AND user_id = ?",
                (rs, rowNum) -> rs.getLong(1),
                ctx.tenantId(), ctx.userId()
        );
        Long currentPermVer = permVers.isEmpty() ? null : permVers.getFirst();
        if (currentPermVer == null || currentPermVer != ctx.permissionVersion()) {
            markFailedLocked(ctx, "PERMISSION_CHANGED", "执行期间账号权限发生变更，已中止本次提交", true);
            return false;
        }

        // 二次核验被直接应用或引用的记忆版本是否仍生效
        for (MemoryUsageRef u : delta.usageLogs()) {
            if ("APPLIED".equals(u.usageKind()) || "CITED".equals(u.usageKind())) {
                Integer cnt = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM memory_v2.memory_item WHERE tenant_id = ? AND user_id = ? AND id = ? AND state = 'ACTIVE' AND active_version = ?",
                        Integer.class, ctx.tenantId(), ctx.userId(), u.itemId(), u.version()
                );
                if (cnt == null || cnt == 0) {
                    markFailedLocked(ctx, "MEMORY_CHANGED", "执行期间引用的个人记忆版本已变化，请重试", true);
                    return false;
                }
            }
        }

        // 二次核验本轮结果所需能力在提交时仍处于启用状态（执行中关闭能力则中止提交，不落任何消息/证据/提案）
        java.util.Set<String> requiredCaps = new java.util.LinkedHashSet<>(delta.requiredCapabilities());
        if (delta.proposal() != null) {
            requiredCaps.add(com.ebpm.memory.v2.engine.CapabilityKinds.MEMORY_PROPOSE);
        }
        if (!requiredCaps.isEmpty()
                && (ctx.capabilities() == null || !ctx.capabilities().containsAll(requiredCaps))) {
            markFailedLocked(ctx, "CAPABILITY_CHANGED", "执行期间相关能力已关闭，已中止本次提交", false);
            return false;
        }

        int userSeq = session.lastSeq() + 1;
        int assistantSeq = session.lastSeq() + 2;
        UUID userMsgId = UUID.randomUUID();
        UUID assistantMsgId = UUID.randomUUID();
        boolean excludedFromArchive = "READ_ONLY".equals(ctx.mode());

        jdbcTemplate.update(
                """
                INSERT INTO memory_v2.message (
                    id, session_id, tenant_id, user_id, seq, turn_id, role,
                    content_cipher, card_ref, access_scope, mode, excluded_from_archive
                ) VALUES (?, ?, ?, ?, ?, ?, 'user', ?, NULL, 'OWNER', ?, ?)
                """,
                userMsgId, ctx.sessionId(), ctx.tenantId(), ctx.userId(), userSeq,
                ctx.turnId(), cipherService.encrypt(ctx.message()), ctx.mode(), excludedFromArchive
        );

        UUID cardRef = delta.evidence() != null ? delta.evidence().queryRef()
                : (delta.proposal() != null ? delta.proposal().proposalId() : null);

        jdbcTemplate.update(
                """
                INSERT INTO memory_v2.message (
                    id, session_id, tenant_id, user_id, seq, turn_id, role,
                    content_cipher, card_ref, access_scope, mode, excluded_from_archive
                ) VALUES (?, ?, ?, ?, ?, ?, 'assistant', ?, ?, 'OWNER', ?, ?)
                """,
                assistantMsgId, ctx.sessionId(), ctx.tenantId(), ctx.userId(), assistantSeq,
                ctx.turnId(), cipherService.encrypt(delta.text()), cardRef, ctx.mode(), excludedFromArchive
        );

        if (delta.evidence() != null) {
            EvidenceDto ev = delta.evidence();
            OffsetDateTime asOf = OffsetDateTime.parse(ev.asOf());
            Timestamp exp = Timestamp.from(asOf.plusHours(24).toInstant());
            jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.evidence (
                        query_ref, turn_id, tenant_id, user_id, source, as_of, scope,
                        filter_digest, filter_display, scope_version, rule_version,
                        total, returned, rows_cipher, expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    ev.queryRef(), ctx.turnId(), ctx.tenantId(), ctx.userId(), ev.source(),
                    Timestamp.from(asOf.toInstant()), ev.scope(),
                    delta.filterDigest() != null ? delta.filterDigest() : "",
                    ev.filterDisplay(), ctx.permissionVersion(), ev.ruleVersion(),
                    ev.total(), ev.returned(),
                    cipherService.encrypt(delta.rowsJson() != null ? delta.rowsJson() : "[]"),
                    exp
            );
        }

        if (delta.proposal() != null && "NORMAL".equals(ctx.mode())) {
            ProposalDto p = delta.proposal();
            String scopeKind = "GLOBAL".equalsIgnoreCase(p.scope()) ? "GLOBAL" : "FLOW";
            String scopeId = "GLOBAL".equals(scopeKind) ? "GLOBAL" : p.scope().substring(5).trim();
            jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.proposal (
                        id, turn_id, tenant_id, user_id, operation, memory_type,
                        key, normalized_key, scope, scope_kind, scope_id,
                        old_value, new_value, target_flow_id, target_stage_id, source_excerpt, source_message_id,
                        expected_memory_version, expires_at, state
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')
                    """,
                    p.proposalId(), ctx.turnId(), ctx.tenantId(), ctx.userId(),
                    p.operation(), p.memoryType(),
                    p.key(), MemoryKeyNormalizer.normalizeKey(p.key()),
                    p.scope(), scopeKind, scopeId,
                    p.oldValue() != null ? cipherService.encryptNullable(p.oldValue()) : null,
                    p.newValue() != null ? cipherService.encryptNullable(p.newValue()) : null,
                    delta.proposalTargetFlowId(), delta.proposalTargetStageId(),
                    cipherService.encryptNullable(p.sourceExcerpt()), userMsgId,
                    p.expectedMemoryVersion(),
                    Timestamp.from(OffsetDateTime.parse(p.expiresAt()).toInstant())
            );
            jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.source_link (
                        id, tenant_id, user_id, parent_kind, parent_id, parent_version, derived_kind, derived_id
                    ) VALUES (?, ?, ?, 'MESSAGE', ?, 1, 'PROPOSAL', ?)
                    """,
                    UUID.randomUUID(), ctx.tenantId(), ctx.userId(), userMsgId.toString(), p.proposalId().toString()
            );
        }

        // M10：READ_ONLY 暂停记忆模式下禁止写入个人记忆热度/使用记录
        if (!"READ_ONLY".equals(ctx.mode())) {
            for (MemoryUsageRef u : delta.usageLogs()) {
                jdbcTemplate.update(
                        """
                        INSERT INTO memory_v2.memory_usage_log (
                            id, turn_id, tenant_id, user_id, item_id, item_version, usage_kind
                        ) VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (turn_id, item_id, item_version, usage_kind) DO NOTHING
                        """,
                        UUID.randomUUID(), ctx.turnId(), ctx.tenantId(), ctx.userId(),
                        u.itemId(), u.version(), u.usageKind()
                );
            }
        }

        int newSessionVersion = session.version() + 1;
        EvidenceDto persistedEvidence = delta.evidence() == null ? null : new EvidenceDto(
                delta.evidence().queryRef(),
                delta.evidence().source(),
                delta.evidence().asOf(),
                delta.evidence().scope(),
                delta.evidence().filterDisplay(),
                delta.evidence().ruleVersion(),
                delta.evidence().total(),
                delta.evidence().returned(),
                List.of()
        );
        String persistedText = "TICKETS".equals(delta.kind()) && delta.evidence() != null
                ? "[已加密并由受控引用关联，读取时实时复核权限与有效期]"
                : cipherService.encryptNullable(delta.text());
        ProposalDto persistedProposal = encryptProposal(delta.proposal());
        ResultDto resultDto = new ResultDto(
                delta.sourceRefs() != null ? delta.sourceRefs() : List.of(),
                newSessionVersion,
                delta.kind(),
                delta.verdict(),
                persistedText,
                persistedEvidence,
                persistedProposal,
                delta.proofs()
        );
        String resultJson = objectMapper.writeValueAsString(resultDto);
        String wsJson = objectMapper.writeValueAsString(delta.nextWorkingState());
        String currentPlainTitle = cipherService.decryptIfEncrypted(session.title());
        String nextPlainTitle = "新对话".equals(currentPlainTitle) ? formatTitle(ctx.message()) : currentPlainTitle;
        String nextTitle = cipherService.encryptNullable(nextPlainTitle);

        jdbcTemplate.update(
                """
                UPDATE memory_v2.turn
                SET state = 'COMPLETED', result_json = CAST(? AS jsonb),
                    input_cipher = '', lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                resultJson, ctx.turnId(), ctx.tenantId(), ctx.userId()
        );

        jdbcTemplate.update(
                """
                UPDATE memory_v2.session
                SET version = ?, last_seq = ?, active_turn_id = NULL,
                    working_state = CAST(? AS jsonb), title = ?, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND user_id = ? AND id = ?
                """,
                newSessionVersion, assistantSeq, wsJson, nextTitle,
                ctx.tenantId(), ctx.userId(), ctx.sessionId()
        );
        return true;
    }

    private ProposalDto encryptProposal(ProposalDto p) {
        if (p == null) {
            return null;
        }
        return new ProposalDto(
                p.proposalId(),
                p.operation(),
                p.memoryType(),
                p.key(),
                p.scope(),
                cipherService.encryptNullable(p.oldValue()),
                cipherService.encryptNullable(p.newValue()),
                cipherService.encryptNullable(p.sourceExcerpt()),
                p.expectedMemoryVersion(),
                p.expiresAt()
        );
    }

    @Transactional
    public void commitFailure(
            String tenantId,
            String userId,
            UUID turnId,
            UUID sessionId,
            int claimedAttempt,
            String errorCode,
            String errorMessage) {
        List<TurnRowLock> turns = jdbcTemplate.query(
                """
                SELECT state, attempt, expected_version,
                       (lease_until IS NOT NULL AND lease_until > CURRENT_TIMESTAMP) AS lease_valid,
                       (deadline > CURRENT_TIMESTAMP) AS within_deadline
                FROM memory_v2.turn WHERE id = ? AND tenant_id = ? AND user_id = ? FOR UPDATE
                """,
                (rs, rowNum) -> new TurnRowLock(
                        rs.getString("state"),
                        rs.getInt("attempt"),
                        rs.getInt("expected_version"),
                        rs.getBoolean("lease_valid"),
                        rs.getBoolean("within_deadline")
                ),
                turnId, tenantId, userId
        );
        if (turns.isEmpty()) {
            return;
        }
        TurnRowLock turn = turns.getFirst();
        if ((!"RUNNING".equals(turn.state()) && !"QUEUED".equals(turn.state()))
                || (claimedAttempt > 0 && turn.attempt() != claimedAttempt)) {
            return;
        }
        jdbcTemplate.query(
                "SELECT id FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getObject(1, UUID.class),
                tenantId, userId, sessionId
        );
        jdbcTemplate.update(
                """
                UPDATE memory_v2.turn
                SET state = 'FAILED', error_code = ?, error_message = ?, lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                errorCode, truncateMsg(errorMessage), turnId, tenantId, userId
        );
        jdbcTemplate.update(
                "UPDATE memory_v2.session SET active_turn_id = NULL, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND id = ? AND active_turn_id = ?",
                tenantId, userId, sessionId, turnId
        );
    }

    private void markFailedLocked(TurnContext ctx, String code, String msg, boolean retryable) {
        jdbcTemplate.update(
                """
                UPDATE memory_v2.turn
                SET state = 'FAILED', error_code = ?, error_message = ?, lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                code, truncateMsg(msg), ctx.turnId(), ctx.tenantId(), ctx.userId()
        );
        jdbcTemplate.update(
                "UPDATE memory_v2.session SET active_turn_id = NULL, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND id = ? AND active_turn_id = ?",
                ctx.tenantId(), ctx.userId(), ctx.sessionId(), ctx.turnId()
        );
    }

    private static String formatTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return "新对话";
        }
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 28 ? trimmed.substring(0, 28) + "..." : trimmed;
    }

    private static String truncateMsg(String msg) {
        if (msg == null || msg.isBlank()) {
            return "处理失败";
        }
        return msg.length() > 256 ? msg.substring(0, 256) : msg;
    }

    private record TurnRowLock(String state, int attempt, int expectedVersion, boolean leaseValid, boolean withinDeadline) {}
    private record SessionRowLock(int version, int lastSeq, UUID activeTurnId, String title) {}
}
