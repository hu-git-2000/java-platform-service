package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.model.V2Dtos.ArchiveReceiptDto;
import com.ebpm.memory.v2.model.V2Dtos.ArchiveRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.ArchiveStatusDto;
import com.ebpm.memory.v2.model.V2Dtos.ErrorDto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * M2 会话归档与滚动摘要任务入队服务（M02 / M08 / M09）：
 * - 空会话明确拒绝归档；
 * - 归档递增 archive_epoch，仅匹配当前代次的归档结果才允许发布；
 * - 滚动摘要按 covered_seq 与 last_seq 差值触发，按单调游标幂等入队。
 */
@Service
public class ArchiveService {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;

    public ArchiveService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
    }

    public ArchiveReceiptDto startArchive(
            UserContext actor, UUID sessionId, String idempotencyKey, ArchiveRequestDto req) {
        TurnCoordinator.validateIdempotencyKey(idempotencyKey);
        if (req == null || req.expectedSessionVersion() == null || req.expectedSessionVersion() < 0) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "expectedSessionVersion 必须为 >= 0 的整数");
        }
        ensureSchemaReady();

        String key = idempotencyKey.trim();
        String bodyHash = cipherService.digestBody("ARCHIVE:" + sessionId + ":" + req.expectedSessionVersion());

        return transactionTemplate.execute(status -> {
            int inserted = jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.request_receipt (
                        id, tenant_id, user_id, operation, request_key, body_hash, response_status, result_json, expires_at
                    ) VALUES (?, ?, ?, 'SESSION_ARCHIVE', ?, ?, 0, '{}'::jsonb, ?)
                    ON CONFLICT (tenant_id, user_id, operation, request_key) DO NOTHING
                    """,
                    UUID.randomUUID(), actor.tenantId(), actor.userId(), key, bodyHash,
                    Timestamp.from(Instant.now().plusSeconds(86400))
            );
            if (inserted == 0) {
                ReceiptRow r = jdbcTemplate.query(
                        """
                        SELECT body_hash, response_status, result_json::text AS result_text
                        FROM memory_v2.request_receipt
                        WHERE tenant_id = ? AND user_id = ? AND operation = 'SESSION_ARCHIVE' AND request_key = ?
                        FOR UPDATE
                        """,
                        (rs, rowNum) -> new ReceiptRow(
                                rs.getString("body_hash"),
                                rs.getInt("response_status"),
                                rs.getString("result_text")
                        ),
                        actor.tenantId(), actor.userId(), key
                ).stream().findFirst().orElseThrow(() ->
                        V2ApiException.conflict("KEY_REUSED", "归档幂等回执冲突，请使用新的 Idempotency-Key"));
                if (!bodyHash.equals(r.bodyHash())) {
                    throw V2ApiException.conflict("KEY_REUSED", "同一 Idempotency-Key 不能用于不同的归档请求");
                }
                if (r.responseStatus() != 202) {
                    throw V2ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "相同归档请求正在处理中，请稍后重试");
                }
                return objectMapper.readValue(r.resultText(), ArchiveReceiptDto.class);
            }

            List<SessionArchiveLock> rows = jdbcTemplate.query(
                    """
                    SELECT version, last_seq, covered_seq, active_turn_id, archive_state, archive_epoch
                    FROM memory_v2.session
                    WHERE tenant_id = ? AND user_id = ? AND id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new SessionArchiveLock(
                            rs.getInt("version"),
                            rs.getInt("last_seq"),
                            rs.getInt("covered_seq"),
                            rs.getObject("active_turn_id", UUID.class),
                            rs.getString("archive_state"),
                            rs.getInt("archive_epoch")
                    ),
                    actor.tenantId(), actor.userId(), sessionId
            );
            if (rows.isEmpty()) {
                throw V2ApiException.notFound("会话不存在或无权访问");
            }
            SessionArchiveLock session = rows.getFirst();
            if (!Objects.equals(session.version(), req.expectedSessionVersion())) {
                throw V2ApiException.conflict("VERSION_CONFLICT", "会话版本已变更，请刷新后重试归档");
            }
            if (session.activeTurnId() != null) {
                throw V2ApiException.conflict("SESSION_BUSY", "当前会话有正在执行的轮次，请等待完成后再发起归档");
            }
            if (session.lastSeq() <= 0) {
                throw V2ApiException.unprocessable("EMPTY_SESSION", "空会话没有对话记录，无法发起归档");
            }
            Integer archivableCnt = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*) FROM memory_v2.message
                    WHERE tenant_id = ? AND user_id = ? AND session_id = ?
                      AND excluded_from_archive = FALSE AND deleted_at IS NULL
                    """,
                    Integer.class, actor.tenantId(), actor.userId(), sessionId
            );
            if (archivableCnt == null || archivableCnt == 0) {
                throw V2ApiException.unprocessable("NO_ARCHIVABLE_CONTENT", "当前会话仅包含暂停记忆（READ_ONLY）或已删除消息，没有可归档内容");
            }
            if ("ARCHIVING".equals(session.archiveState())) {
                throw V2ApiException.conflict("ARCHIVE_IN_PROGRESS", "当前会话正在归档中，请勿重复发起");
            }

            int nextEpoch = session.archiveEpoch() + 1;
            int targetSeq = session.lastSeq();
            jdbcTemplate.update(
                    "UPDATE memory_v2.session SET archive_state = 'ARCHIVING', archive_epoch = ?, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND id = ?",
                    nextEpoch, actor.tenantId(), actor.userId(), sessionId
            );

            String dedupKey = "ARCHIVE:" + sessionId + ":" + nextEpoch;
            jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.job (
                        id, kind, tenant_id, user_id, entity_id, source_version, dedup_key, state, next_run
                    ) VALUES (?, 'ARCHIVE_SUMMARY', ?, ?, ?, ?, ?, 'PENDING', CURRENT_TIMESTAMP)
                    ON CONFLICT (dedup_key) DO NOTHING
                    """,
                    UUID.randomUUID(), actor.tenantId(), actor.userId(), sessionId, nextEpoch, dedupKey
            );

            ArchiveReceiptDto receipt = new ArchiveReceiptDto(
                    sessionId, nextEpoch, targetSeq, session.coveredSeq(), session.version(), "ARCHIVING"
            );
            jdbcTemplate.update(
                    """
                    UPDATE memory_v2.request_receipt
                    SET response_status = 202, result_json = CAST(? AS jsonb)
                    WHERE tenant_id = ? AND user_id = ? AND operation = 'SESSION_ARCHIVE' AND request_key = ?
                    """,
                    objectMapper.writeValueAsString(receipt),
                    actor.tenantId(), actor.userId(), key
            );
            return receipt;
        });
    }

    public ArchiveStatusDto getArchiveStatus(UserContext actor, UUID sessionId) {
        ensureSchemaReady();
        List<SessionArchiveLock> rows = jdbcTemplate.query(
                """
                SELECT version, last_seq, covered_seq, active_turn_id, archive_state, archive_epoch
                FROM memory_v2.session
                WHERE tenant_id = ? AND user_id = ? AND id = ?
                """,
                (rs, rowNum) -> new SessionArchiveLock(
                        rs.getInt("version"),
                        rs.getInt("last_seq"),
                        rs.getInt("covered_seq"),
                        rs.getObject("active_turn_id", UUID.class),
                        rs.getString("archive_state"),
                        rs.getInt("archive_epoch")
                ),
                actor.tenantId(), actor.userId(), sessionId
        );
        if (rows.isEmpty()) {
            throw V2ApiException.notFound("会话不存在或无权访问");
        }
        SessionArchiveLock session = rows.getFirst();
        if (session.archiveEpoch() <= 0) {
            throw V2ApiException.notFound("该会话尚未发起过归档");
        }
        String state = session.archiveState();
        ErrorDto err = null;
        if ("ERROR".equals(state)) {
            List<String> codes = jdbcTemplate.query(
                    """
                    SELECT error_code FROM memory_v2.job
                    WHERE kind = 'ARCHIVE_SUMMARY' AND tenant_id = ? AND user_id = ? AND entity_id = ? AND source_version = ?
                    ORDER BY updated_at DESC LIMIT 1
                    """,
                    (rs, rowNum) -> rs.getString(1),
                    actor.tenantId(), actor.userId(), sessionId, session.archiveEpoch()
            );
            String errCode = (codes.isEmpty() || codes.getFirst() == null) ? "ARCHIVE_FAILED" : codes.getFirst();
            err = new ErrorDto(errCode, "归档摘要生成失败，请重试", true, UUID.randomUUID());
        } else if (!"READY".equals(state) && !"ARCHIVING".equals(state)) {
            throw V2ApiException.notFound("该会话已重新开启，当前没有进行中或已就绪的归档");
        }
        int coveredSeq = session.coveredSeq();
        if ("READY".equals(state)) {
            List<Integer> archiveSeqs = jdbcTemplate.query(
                    """
                    SELECT through_seq FROM memory_v2.summary
                    WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND kind = 'ARCHIVE' AND archive_epoch = ? AND status = 'ACTIVE'
                    ORDER BY created_at DESC LIMIT 1
                    """,
                    (rs, rowNum) -> (Integer) rs.getObject("through_seq"),
                    actor.tenantId(), actor.userId(), sessionId, session.archiveEpoch()
            );
            if (!archiveSeqs.isEmpty() && archiveSeqs.getFirst() != null) {
                coveredSeq = archiveSeqs.getFirst();
            }
        }
        return new ArchiveStatusDto(
                sessionId,
                session.archiveEpoch(),
                Math.max(1, session.lastSeq()),
                coveredSeq,
                session.version(),
                state,
                err
        );
    }

    /** 提交成功后按未覆盖消息数量幂等入队滚动摘要任务（M01 / M02）。 */
    public static void enqueueRollingSummaryIfDue(
            JdbcTemplate jdbcTemplate,
            EbpmProperties properties,
            String tenantId,
            String userId,
            UUID sessionId) {
        int trigger = Math.max(2, properties.getV2().getRollingSummaryTriggerMessages());
        List<int[]> counts = jdbcTemplate.query(
                "SELECT last_seq, covered_seq FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ?",
                (rs, rowNum) -> new int[]{rs.getInt("last_seq"), rs.getInt("covered_seq")},
                tenantId, userId, sessionId
        );
        if (counts.isEmpty()) {
            return;
        }
        int lastSeq = counts.getFirst()[0];
        int coveredSeq = counts.getFirst()[1];
        if (lastSeq - coveredSeq < trigger) {
            return;
        }
        String dedupKey = "ROLLING:" + sessionId + ":" + coveredSeq;
        jdbcTemplate.update(
                """
                INSERT INTO memory_v2.job (
                    id, kind, tenant_id, user_id, entity_id, source_version, dedup_key, state, next_run
                ) VALUES (?, 'ROLLING_SUMMARY', ?, ?, ?, ?, ?, 'PENDING', CURRENT_TIMESTAMP)
                ON CONFLICT (dedup_key) DO UPDATE
                SET state = 'PENDING', attempt = 0, error_code = NULL, lease_until = NULL,
                    next_run = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE memory_v2.job.state = 'FAILED'
                """,
                UUID.randomUUID(), tenantId, userId, sessionId, coveredSeq, dedupKey
        );
    }

    private void ensureSchemaReady() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.session')", String.class);
        if (reg == null) {
            throw V2ApiException.unavailable("SCHEMA_NOT_READY", "V2 会话表尚未初始化", false);
        }
    }

    private record ReceiptRow(String bodyHash, int responseStatus, String resultText) {}
    private record SessionArchiveLock(
            int version, int lastSeq, int coveredSeq, UUID activeTurnId, String archiveState, int archiveEpoch
    ) {}
}
