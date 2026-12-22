package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.model.V2Dtos.HistoryMessageDto;
import com.ebpm.memory.v2.model.V2Dtos.SummaryRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.SummaryResponseDto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * M2 后台摘要与归档工作进程（ROLLING_SUMMARY 与 ARCHIVE_SUMMARY）：
 * - 领取任务并维护单调游标（covered_seq）与归档代次（archive_epoch）；
 * - 严格排除 READ_ONLY 轮次（excluded_from_archive = TRUE）与已删除消息；
 * - 失效证据与能力受限消息在送入摘要前替换为屏蔽占位符；
 * - 过期代次或游标已推进时拒绝发布，失败显式留痕。
 */
@Service
public class SummaryJobWorker {

    private static final int ROLLING_BATCH_MESSAGES = 20;
    private static final int ARCHIVE_BATCH_MESSAGES = 90;
    private static final int MAX_JOB_ATTEMPTS = 3;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EbpmProperties properties;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;
    private final SummaryClient summaryClient;
    private final CapabilityRegistry capabilityRegistry;
    private final SubjectAccessGuard subjectAccessGuard;
    private final V2OperationalService operationalService;

    public SummaryJobWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            EbpmProperties properties,
            CipherService cipherService,
            ObjectMapper objectMapper,
            SummaryClient summaryClient,
            CapabilityRegistry capabilityRegistry,
            SubjectAccessGuard subjectAccessGuard) {
        this(jdbcTemplate, transactionTemplate, properties, cipherService, objectMapper, summaryClient,
                capabilityRegistry, subjectAccessGuard, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SummaryJobWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            EbpmProperties properties,
            CipherService cipherService,
            ObjectMapper objectMapper,
            SummaryClient summaryClient,
            CapabilityRegistry capabilityRegistry,
            SubjectAccessGuard subjectAccessGuard,
            @org.springframework.beans.factory.annotation.Autowired(required = false) V2OperationalService operationalService) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
        this.summaryClient = summaryClient;
        this.capabilityRegistry = capabilityRegistry;
        this.subjectAccessGuard = subjectAccessGuard;
        this.operationalService = operationalService;
    }

    @Scheduled(fixedDelay = 1200)
    public void scheduledLoop() {
        if (!properties.getV2().isEnabled() || !properties.getV2().getWorker().isEnabled()) {
            return;
        }
        if (!jobTableExists()) {
            return;
        }
        reapExpiredJobs();
        processNextJob();
    }

    public int reapExpiredJobs() {
        if (!jobTableExists()) {
            return 0;
        }
        List<ClaimedJob> expired = jdbcTemplate.query(
                """
                SELECT id, kind, tenant_id, user_id, entity_id, source_version, attempt
                FROM memory_v2.job
                WHERE state = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP AND attempt >= 3
                LIMIT 20
                """,
                (rs, rowNum) -> new ClaimedJob(
                        rs.getObject("id", UUID.class),
                        rs.getString("kind"),
                        rs.getString("tenant_id"),
                        rs.getString("user_id"),
                        rs.getObject("entity_id", UUID.class),
                        rs.getInt("source_version"),
                        rs.getInt("attempt")
                )
        );
        int reaped = 0;
        for (ClaimedJob job : expired) {
            markFailed(job, "JOB_TIMEOUT", false);
            reaped++;
        }
        return reaped;
    }

    public boolean processNextJob() {
        if (!jobTableExists()) {
            return false;
        }
        ClaimedJob job = claimNext();
        if (job == null) {
            return false;
        }
        long startedAt = System.nanoTime();
        boolean isArchiveJob = "ARCHIVE_SUMMARY".equals(job.kind());
        String archiveOutcome = "ERROR";
        try {
            boolean isArchive = "ARCHIVE_SUMMARY".equals(job.kind());
            SessionSnapshot session = loadSession(job);
            if (session == null) {
                markCancelled(job);
                return true;
            }
            if (isArchive) {
                if (!"ARCHIVING".equals(session.archiveState()) || session.archiveEpoch() != job.sourceVersion()) {
                    markCancelled(job);
                    return true;
                }
            } else {
                if (session.coveredSeq() != job.sourceVersion() || session.lastSeq() <= session.coveredSeq()) {
                    markCancelled(job);
                    return true;
                }
            }

            int previousThrough = isArchive ? 0 : session.coveredSeq();
            int targetSeq = isArchive
                    ? session.lastSeq()
                    : Math.min(session.lastSeq(), previousThrough + ROLLING_BATCH_MESSAGES);
            if (targetSeq <= previousThrough) {
                markCancelled(job);
                return true;
            }

            String previousSummary = isArchive ? "" : loadActiveRollingSummary(job, previousThrough);
            SubjectAccessGuard.PrincipalState principal = subjectAccessGuard.loadPrincipalState(job.tenantId(), job.userId());
            if (principal == null) {
                markFailed(job, "UNAUTHORIZED", false);
                return true;
            }
            UserContext actor = new UserContext(
                    principal.tenantId(), principal.userId(), principal.displayName(), principal.allowedDepts()
            );
            List<String> currentCaps = capabilityRegistry.resolveCapabilities(actor, "NORMAL");

            int batchSize = isArchive ? ARCHIVE_BATCH_MESSAGES : ROLLING_BATCH_MESSAGES;
            int cursor = previousThrough;
            String runningSummary = previousSummary;
            SummaryResponseDto finalResp = null;

            while (cursor < targetSeq) {
                if (isArchive) {
                    SessionSnapshot latest = loadSession(job);
                    if (latest == null || !"ARCHIVING".equals(latest.archiveState()) || latest.archiveEpoch() != job.sourceVersion()) {
                        markCancelled(job);
                        return true;
                    }
                }
                int batchEnd = Math.min(targetSeq, cursor + batchSize);
                List<RawMsgRow> rawRows = jdbcTemplate.query(
                        """
                        SELECT seq, role, content_cipher, card_ref, turn_id, excluded_from_archive, deleted_at
                        FROM memory_v2.message
                        WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND seq > ? AND seq <= ?
                        ORDER BY seq ASC
                        """,
                        (rs, rowNum) -> new RawMsgRow(
                                rs.getInt("seq"),
                                rs.getString("role"),
                                rs.getString("content_cipher"),
                                rs.getObject("card_ref", UUID.class),
                                rs.getObject("turn_id", UUID.class),
                                rs.getBoolean("excluded_from_archive"),
                                rs.getTimestamp("deleted_at")
                        ),
                        job.tenantId(), job.userId(), job.entityId(), cursor, batchEnd
                );

                List<UUID> cardRefs = rawRows.stream()
                        .filter(r -> !r.excludedFromArchive() && r.deletedAt() == null)
                        .map(RawMsgRow::cardRef)
                        .filter(Objects::nonNull)
                        .toList();
                Map<UUID, Boolean> evValidity = subjectAccessGuard.checkEvidenceValidity(job.tenantId(), job.userId(), cardRefs);
                Set<UUID> capRestricted = subjectAccessGuard.findCapabilityRestrictedTurns(
                        job.tenantId(), job.userId(),
                        rawRows.stream()
                                .filter(r -> !r.excludedFromArchive() && r.deletedAt() == null && "assistant".equals(r.role()))
                                .map(RawMsgRow::turnId)
                                .filter(Objects::nonNull)
                                .toList(),
                        currentCaps
                );

                List<HistoryMessageDto> messages = new ArrayList<>();
                List<Integer> excludedSeqs = new ArrayList<>();
                for (RawMsgRow r : rawRows) {
                    if (r.excludedFromArchive() || r.deletedAt() != null) {
                        excludedSeqs.add(r.seq());
                        continue;
                    }
                    String text;
                    if (r.cardRef() != null && !Boolean.TRUE.equals(evValidity.get(r.cardRef()))) {
                        text = SubjectAccessGuard.REDACTED_MESSAGE_PLACEHOLDER;
                    } else if ("assistant".equals(r.role()) && r.turnId() != null && capRestricted.contains(r.turnId())) {
                        text = SubjectAccessGuard.CAPABILITY_REDACTED_PLACEHOLDER;
                    } else {
                        text = cipherService.decrypt(r.contentCipher());
                    }
                    messages.add(new HistoryMessageDto(r.seq(), r.role(), text));
                }

                Instant deadline = Instant.now().plusSeconds(Math.max(15, properties.getV2().getStepTimeoutSeconds() + 5));
                SummaryRequestDto req = new SummaryRequestDto(
                        UUID.randomUUID(),
                        isArchive ? "ARCHIVE" : "ROLLING",
                        cursor,
                        runningSummary,
                        messages,
                        excludedSeqs,
                        batchEnd,
                        properties.getV2().getPythonProfile(),
                        OffsetDateTime.ofInstant(deadline, ZoneOffset.UTC).toString()
                );

                SummaryResponseDto resp = summaryClient.summarize(req);
                if (resp.throughSeq() != batchEnd) {
                    markFailed(job, "PROTOCOL_MISMATCH", false);
                    return true;
                }
                runningSummary = resp.summary();
                finalResp = resp;
                cursor = batchEnd;
            }
            if (finalResp == null) {
                markCancelled(job);
                return true;
            }
            commitSummary(job, isArchive, previousThrough, finalResp);
            if (isArchive) {
                archiveOutcome = "READY";
            }
        } catch (StepPlannerClient.StepCallException ex) {
            markFailed(job, ex.getCode(), ex.isRetryable());
        } catch (Exception ex) {
            markFailed(job, "INTERNAL_ERROR", false);
        } finally {
            if (isArchiveJob && operationalService != null) {
                operationalService.recordArchiveExecution(archiveOutcome, (System.nanoTime() - startedAt) / 1_000_000L);
            }
        }
        return true;
    }

    private void commitSummary(ClaimedJob job, boolean isArchive, int previousThrough, SummaryResponseDto resp) {
        transactionTemplate.executeWithoutResult(status -> {
            List<JobLockRow> jobs = jdbcTemplate.query(
                    "SELECT state, attempt FROM memory_v2.job WHERE id = ? FOR UPDATE",
                    (rs, rowNum) -> new JobLockRow(rs.getString("state"), rs.getInt("attempt")),
                    job.id()
            );
            if (jobs.isEmpty() || !"RUNNING".equals(jobs.getFirst().state()) || jobs.getFirst().attempt() != job.attempt()) {
                return;
            }

            List<SessionSnapshot> sessions = jdbcTemplate.query(
                    """
                    SELECT last_seq, covered_seq, archive_state, archive_epoch
                    FROM memory_v2.session
                    WHERE tenant_id = ? AND user_id = ? AND id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new SessionSnapshot(
                            rs.getInt("last_seq"),
                            rs.getInt("covered_seq"),
                            rs.getString("archive_state"),
                            rs.getInt("archive_epoch")
                    ),
                    job.tenantId(), job.userId(), job.entityId()
            );
            if (sessions.isEmpty()) {
                jdbcTemplate.update("UPDATE memory_v2.job SET state = 'CANCELLED', lease_until = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?", job.id());
                return;
            }
            SessionSnapshot session = sessions.getFirst();

            if (isArchive) {
                // M09：归档期间会话若被重开或代次已被更新，旧代次严禁发布
                if (!"ARCHIVING".equals(session.archiveState()) || session.archiveEpoch() != job.sourceVersion()) {
                    jdbcTemplate.update("UPDATE memory_v2.job SET state = 'CANCELLED', lease_until = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?", job.id());
                    return;
                }
                jdbcTemplate.update(
                        "UPDATE memory_v2.summary SET status = 'SUPERSEDED' WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND kind = 'ARCHIVE' AND status = 'ACTIVE'",
                        job.tenantId(), job.userId(), job.entityId()
                );
                jdbcTemplate.update(
                        """
                        INSERT INTO memory_v2.summary (
                            id, session_id, tenant_id, user_id, kind, through_seq, archive_epoch, source_version,
                            body_cipher, open_items_json, status
                        ) VALUES (?, ?, ?, ?, 'ARCHIVE', ?, ?, 1, ?, CAST(? AS jsonb), 'ACTIVE')
                        """,
                        UUID.randomUUID(), job.entityId(), job.tenantId(), job.userId(),
                        resp.throughSeq(), job.sourceVersion(),
                        cipherService.encrypt(resp.summary()),
                        objectMapper.writeValueAsString(resp.openItems() != null ? resp.openItems() : List.of())
                );
                jdbcTemplate.update(
                        "UPDATE memory_v2.session SET archive_state = 'READY', updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND id = ?",
                        job.tenantId(), job.userId(), job.entityId()
                );
            } else {
                // M02：游标单调性保护，乱序/重复任务不覆盖已推进的 covered_seq
                if (session.coveredSeq() != previousThrough || resp.throughSeq() <= session.coveredSeq() || resp.throughSeq() > session.lastSeq()) {
                    jdbcTemplate.update("UPDATE memory_v2.job SET state = 'CANCELLED', lease_until = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?", job.id());
                    return;
                }
                Integer maxVerObj = jdbcTemplate.queryForObject(
                        "SELECT COALESCE(MAX(source_version), 0) FROM memory_v2.summary WHERE session_id = ? AND kind = 'ROLLING' AND archive_epoch = 0",
                        Integer.class, job.entityId()
                );
                int nextVer = (maxVerObj == null ? 0 : maxVerObj) + 1;
                jdbcTemplate.update(
                        "UPDATE memory_v2.summary SET status = 'SUPERSEDED' WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND kind = 'ROLLING' AND status = 'ACTIVE'",
                        job.tenantId(), job.userId(), job.entityId()
                );
                jdbcTemplate.update(
                        """
                        INSERT INTO memory_v2.summary (
                            id, session_id, tenant_id, user_id, kind, through_seq, archive_epoch, source_version,
                            body_cipher, open_items_json, status
                        ) VALUES (?, ?, ?, ?, 'ROLLING', ?, 0, ?, ?, CAST(? AS jsonb), 'ACTIVE')
                        """,
                        UUID.randomUUID(), job.entityId(), job.tenantId(), job.userId(),
                        resp.throughSeq(), nextVer,
                        cipherService.encrypt(resp.summary()),
                        objectMapper.writeValueAsString(resp.openItems() != null ? resp.openItems() : List.of())
                );
                jdbcTemplate.update(
                        "UPDATE memory_v2.session SET covered_seq = ?, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND id = ?",
                        resp.throughSeq(), job.tenantId(), job.userId(), job.entityId()
                );
            }

            jdbcTemplate.update(
                    "UPDATE memory_v2.job SET state = 'SUCCEEDED', lease_until = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    job.id()
            );
        });
    }

    private void markFailed(ClaimedJob job, String errorCode, boolean retryable) {
        transactionTemplate.executeWithoutResult(status -> {
            // 滚动摘要遇到可重试故障且未达上限时回到 PENDING，避免游标永久卡死（M02）
            if ("ROLLING_SUMMARY".equals(job.kind()) && retryable && job.attempt() < MAX_JOB_ATTEMPTS) {
                jdbcTemplate.update(
                        """
                        UPDATE memory_v2.job
                        SET state = 'PENDING', error_code = ?, lease_until = NULL,
                            next_run = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND attempt = ?
                        """,
                        errorCode, job.id(), job.attempt()
                );
                return;
            }
            jdbcTemplate.update(
                    "UPDATE memory_v2.job SET state = 'FAILED', error_code = ?, lease_until = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND attempt = ?",
                    errorCode, job.id(), job.attempt()
            );
            if ("ARCHIVE_SUMMARY".equals(job.kind())) {
                jdbcTemplate.update(
                        """
                        UPDATE memory_v2.session
                        SET archive_state = 'ERROR', updated_at = CURRENT_TIMESTAMP
                        WHERE tenant_id = ? AND user_id = ? AND id = ? AND archive_state = 'ARCHIVING' AND archive_epoch = ?
                        """,
                        job.tenantId(), job.userId(), job.entityId(), job.sourceVersion()
                );
            }
        });
    }

    private void markCancelled(ClaimedJob job) {
        jdbcTemplate.update(
                "UPDATE memory_v2.job SET state = 'CANCELLED', lease_until = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND attempt = ?",
                job.id(), job.attempt()
        );
    }

    private ClaimedJob claimNext() {
        return transactionTemplate.execute(status -> {
            List<ClaimedJob> rows = jdbcTemplate.query(
                    """
                    SELECT id, kind, tenant_id, user_id, entity_id, source_version, attempt
                    FROM memory_v2.job
                    WHERE kind IN ('ROLLING_SUMMARY', 'ARCHIVE_SUMMARY')
                      AND ((state = 'PENDING' AND next_run <= CURRENT_TIMESTAMP)
                        OR (state = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP AND attempt < 3))
                    ORDER BY next_run ASC, created_at ASC
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                    """,
                    (rs, rowNum) -> new ClaimedJob(
                            rs.getObject("id", UUID.class),
                            rs.getString("kind"),
                            rs.getString("tenant_id"),
                            rs.getString("user_id"),
                            rs.getObject("entity_id", UUID.class),
                            rs.getInt("source_version"),
                            rs.getInt("attempt") + 1
                    )
            );
            if (rows.isEmpty()) {
                return null;
            }
            ClaimedJob claimed = rows.getFirst();
            Instant leaseUntil = Instant.now().plusSeconds(properties.getV2().getLeaseSeconds());
            jdbcTemplate.update(
                    "UPDATE memory_v2.job SET state = 'RUNNING', attempt = ?, lease_until = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    claimed.attempt(), Timestamp.from(leaseUntil), claimed.id()
            );
            return claimed;
        });
    }

    private SessionSnapshot loadSession(ClaimedJob job) {
        List<SessionSnapshot> list = jdbcTemplate.query(
                "SELECT last_seq, covered_seq, archive_state, archive_epoch FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ?",
                (rs, rowNum) -> new SessionSnapshot(
                        rs.getInt("last_seq"),
                        rs.getInt("covered_seq"),
                        rs.getString("archive_state"),
                        rs.getInt("archive_epoch")
                ),
                job.tenantId(), job.userId(), job.entityId()
        );
        return list.isEmpty() ? null : list.getFirst();
    }

    private String loadActiveRollingSummary(ClaimedJob job, int coveredSeq) {
        if (coveredSeq <= 0) {
            return "";
        }
        List<String> list = jdbcTemplate.query(
                """
                SELECT body_cipher FROM memory_v2.summary
                WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND kind = 'ROLLING' AND status = 'ACTIVE' AND through_seq = ?
                ORDER BY source_version DESC LIMIT 1
                """,
                (rs, rowNum) -> cipherService.decrypt(rs.getString("body_cipher")),
                job.tenantId(), job.userId(), job.entityId(), coveredSeq
        );
        return list.isEmpty() ? "" : list.getFirst();
    }

    private boolean jobTableExists() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.job')", String.class);
        return reg != null;
    }

    private record ClaimedJob(UUID id, String kind, String tenantId, String userId, UUID entityId, int sourceVersion, int attempt) {}
    private record SessionSnapshot(int lastSeq, int coveredSeq, String archiveState, int archiveEpoch) {}
    private record JobLockRow(String state, int attempt) {}
    private record RawMsgRow(int seq, String role, String contentCipher, UUID cardRef, UUID turnId, boolean excludedFromArchive, Timestamp deletedAt) {}
}
