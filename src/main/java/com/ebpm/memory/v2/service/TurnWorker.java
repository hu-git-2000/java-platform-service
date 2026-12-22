package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.engine.MemoryEngine;
import com.ebpm.memory.v2.engine.MemoryEngineModels.RecallSnapshot;
import com.ebpm.memory.v2.engine.MemoryEngineModels.TurnContext;
import com.ebpm.memory.v2.engine.MemoryEngineModels.TurnDelta;
import com.ebpm.memory.v2.model.V2Dtos.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * V2 异步轮次工作进程：
 * - 短事务内通过 FOR UPDATE SKIP LOCKED 领取任务，递增 attempt 并设置 20s 租约；
 * - 执行期独立心跳续租（失租即停）并在重试间严格共享 4 次规划与 3 次读取上限；
 * - 历史装载经由 SubjectAccessGuard 统一校验证据时效与权限版本，最终由 CommitService 单事务提交。
 */
@Service
public class TurnWorker {

    private static final int MAX_ATTEMPTS = 2;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EbpmProperties properties;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;
    private final CapabilityRegistry capabilityRegistry;
    private final MemoryEngine memoryEngine;
    private final TurnCoordinator turnCoordinator;
    private final CommitService commitService;
    private final SubjectAccessGuard subjectAccessGuard;
    private final V2OperationalService operationalService;
    private final ScheduledExecutorService leaseHeartbeatExecutor;

    public TurnWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            EbpmProperties properties,
            CipherService cipherService,
            ObjectMapper objectMapper,
            CapabilityRegistry capabilityRegistry,
            MemoryEngine memoryEngine,
            TurnCoordinator turnCoordinator,
            CommitService commitService,
            SubjectAccessGuard subjectAccessGuard) {
        this(jdbcTemplate, transactionTemplate, properties, cipherService, objectMapper, capabilityRegistry,
                memoryEngine, turnCoordinator, commitService, subjectAccessGuard, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TurnWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            EbpmProperties properties,
            CipherService cipherService,
            ObjectMapper objectMapper,
            CapabilityRegistry capabilityRegistry,
            MemoryEngine memoryEngine,
            TurnCoordinator turnCoordinator,
            CommitService commitService,
            SubjectAccessGuard subjectAccessGuard,
            @org.springframework.beans.factory.annotation.Autowired(required = false) V2OperationalService operationalService) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
        this.capabilityRegistry = capabilityRegistry;
        this.memoryEngine = memoryEngine;
        this.turnCoordinator = turnCoordinator;
        this.commitService = commitService;
        this.subjectAccessGuard = subjectAccessGuard;
        this.operationalService = operationalService;
        this.leaseHeartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "v2-lease-heartbeat");
            t.setDaemon(true);
            return t;
        });
    }

    @Scheduled(fixedDelay = 250)
    public void scheduledPoll() {
        if (!properties.getV2().isEnabled() || !properties.getV2().getWorker().isEnabled()) {
            return;
        }
        if (!turnTableExists()) {
            return;
        }
        processNextTurn();
    }

    @Scheduled(fixedDelay = 1000)
    public void reapExpiredTurns() {
        if (!properties.getV2().isEnabled() || !properties.getV2().getWorker().isEnabled()) {
            return;
        }
        if (!turnTableExists()) {
            return;
        }
        List<ExpiredRow> expired = jdbcTemplate.query(
                """
                SELECT id, session_id, tenant_id, user_id, attempt
                FROM memory_v2.turn
                WHERE state IN ('QUEUED', 'RUNNING') AND deadline < CURRENT_TIMESTAMP
                ORDER BY deadline ASC
                LIMIT 20
                """,
                (rs, rowNum) -> new ExpiredRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("session_id", UUID.class),
                        rs.getString("tenant_id"),
                        rs.getString("user_id"),
                        rs.getInt("attempt")
                )
        );
        for (ExpiredRow row : expired) {
            commitService.commitFailure(
                    row.tenantId(), row.userId(), row.id(), row.sessionId(),
                    0, "TURN_TIMEOUT", "请求超过整轮处理时限（45s）"
            );
        }
    }

    /**
     * 领取并执行一个待处理轮次（返回 true 表示本轮处理了一条任务，方便测试确定性触发）。
     */
    public boolean processNextTurn() {
        ClaimedTurn claimed = claimNext();
        if (claimed == null) {
            return false;
        }

        if (Instant.now().isAfter(claimed.deadline())) {
            commitService.commitFailure(
                    claimed.tenantId(), claimed.userId(), claimed.turnId(), claimed.sessionId(),
                    claimed.attempt(), "TURN_TIMEOUT", "轮次排队超时，未执行业务操作"
            );
            return true;
        }
        if (claimed.attempt() > MAX_ATTEMPTS) {
            commitService.commitFailure(
                    claimed.tenantId(), claimed.userId(), claimed.turnId(), claimed.sessionId(),
                    claimed.attempt(), "MAX_RETRIES_EXCEEDED", "超过最大重试次数，请重新发起提问"
            );
            return true;
        }

        long startedAt = System.nanoTime();
        String finalStatus = "FAILED";
        String deltaText = null;
        TurnCoordinator.TurnExecutionBudget budget = new TurnCoordinator.TurnExecutionBudget(4, 3, claimed.deadline());
        try {
            SubjectAccessGuard.PrincipalState principal = subjectAccessGuard.loadPrincipalState(claimed.tenantId(), claimed.userId());
            if (principal == null) {
                commitService.commitFailure(
                        claimed.tenantId(), claimed.userId(), claimed.turnId(), claimed.sessionId(),
                        claimed.attempt(), "UNAUTHORIZED", "用户身份已失效"
                );
                return true;
            }

            TurnRequestDto req = objectMapper.readValue(cipherService.decrypt(claimed.inputCipher()), TurnRequestDto.class);
            var actor = new com.ebpm.memory.model.UserContext(
                    principal.tenantId(), principal.userId(), principal.displayName(), principal.allowedDepts()
            );
            List<String> caps = capabilityRegistry.resolveCapabilities(actor, claimed.mode());
            SessionHistorySnapshot sessionSnap = loadContinuousSessionContext(claimed.tenantId(), claimed.userId(), claimed.sessionId(), caps);

            TurnContext ctx = new TurnContext(
                    principal.tenantId(),
                    principal.userId(),
                    principal.displayName(),
                    principal.allowedDepts(),
                    ZoneId.of(principal.zoneId()),
                    principal.permissionVersion(),
                    principal.memoryEpoch(),
                    claimed.sessionId(),
                    claimed.expectedVersion(),
                    claimed.turnId(),
                    claimed.mode(),
                    claimed.intent(),
                    req.message().trim(),
                    req.page() != null ? req.page() : new PageDto(null, null, null, null, null),
                    caps,
                    Clock.systemUTC()
            );

            RecallSnapshot snap = memoryEngine.prepare(
                    ctx, sessionSnap.summary(), sessionSnap.recent(), sessionSnap.workingState(), sessionSnap.assistantSeqToTurnId()
            );
            AtomicBoolean leaseAlive = new AtomicBoolean(true);
            long heartbeatSec = Math.max(2, properties.getV2().getLeaseSeconds() / 3);
            ScheduledFuture<?> heartbeat = leaseHeartbeatExecutor.scheduleAtFixedRate(() -> {
                try {
                    if (!renewLease(claimed)) {
                        leaseAlive.set(false);
                    }
                } catch (Exception ex) {
                    leaseAlive.set(false);
                }
            }, heartbeatSec, heartbeatSec, TimeUnit.SECONDS);

            TurnDelta delta;
            try {
                if (!renewLease(claimed)) {
                    throw new StepPlannerClient.StepCallException("LEASE_LOST", "轮次租约已失效，停止执行", false, null);
                }
                delta = executeWithSingleTransientRetry(ctx, snap, claimed, budget, () -> leaseAlive.get() && renewLease(claimed));
            } finally {
                heartbeat.cancel(false);
            }

            if (!leaseAlive.get() || !renewLease(claimed)) {
                throw new StepPlannerClient.StepCallException("LEASE_LOST", "轮次提交前检测到租约已过期", false, null);
            }
            // 提交前以最新启用能力构造提交上下文，CommitService 在事务内核对本轮结果所需能力
            TurnContext commitCtx = ctx.withCapabilities(capabilityRegistry.resolveCapabilities(actor, claimed.mode()));
            if (commitService.commitSuccess(commitCtx, claimed.attempt(), delta)) {
                ArchiveService.enqueueRollingSummaryIfDue(
                        jdbcTemplate, properties, claimed.tenantId(), claimed.userId(), claimed.sessionId()
                );
                finalStatus = "COMPLETED";
            } else {
                finalStatus = "CANCELLED";
            }
            deltaText = delta.text();
        } catch (StepPlannerClient.StepCallException ex) {
            commitService.commitFailure(
                    claimed.tenantId(), claimed.userId(), claimed.turnId(), claimed.sessionId(),
                    claimed.attempt(), ex.getCode(), ex.getMessage()
            );
        } catch (Exception ex) {
            commitService.commitFailure(
                    claimed.tenantId(), claimed.userId(), claimed.turnId(), claimed.sessionId(),
                    claimed.attempt(), "INTERNAL_ERROR", "处理轮次失败，请重试"
            );
        } finally {
            if (operationalService != null) {
                long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
                long estTokens = budget.estimatedTokens();
                if (budget.measuredTokens() == 0 && estTokens == 0 && deltaText != null) {
                    estTokens = Math.max(1L, deltaText.length() / 3L);
                }
                operationalService.recordTurnExecution(
                        claimed.mode(), finalStatus, durationMs,
                        budget.executedSteps(), budget.retries(), budget.measuredTokens(), estTokens
                );
            }
        }
        return true;
    }

    private TurnDelta executeWithSingleTransientRetry(
            TurnContext ctx,
            RecallSnapshot snap,
            ClaimedTurn claimed,
            TurnCoordinator.TurnExecutionBudget budget,
            java.util.function.BooleanSupplier leaseCheck) {
        try {
            return turnCoordinator.executeLoop(ctx, snap, budget, leaseCheck);
        } catch (StepPlannerClient.StepCallException ex) {
            if (!ex.isRetryable() || budget.remainingPlannings() <= 0 || Instant.now().plusSeconds(3).isAfter(claimed.deadline())) {
                throw ex;
            }
            // 暂态失败时在剩余总预算与同一规划配额内重读权限与数据后重试至多 1 次
            SubjectAccessGuard.PrincipalState refreshed = subjectAccessGuard.loadPrincipalState(claimed.tenantId(), claimed.userId());
            if (refreshed == null) {
                throw new StepPlannerClient.StepCallException("UNAUTHORIZED", "用户身份已失效", false, ex);
            }
            var actor = new com.ebpm.memory.model.UserContext(
                    refreshed.tenantId(), refreshed.userId(), refreshed.displayName(), refreshed.allowedDepts()
            );
            List<String> retryCaps = capabilityRegistry.resolveCapabilities(actor, ctx.mode());
            TurnContext retryCtx = new TurnContext(
                    refreshed.tenantId(), refreshed.userId(), refreshed.displayName(), refreshed.allowedDepts(),
                    ZoneId.of(refreshed.zoneId()), refreshed.permissionVersion(), refreshed.memoryEpoch(),
                    ctx.sessionId(), ctx.sessionVersion(), ctx.turnId(), ctx.mode(), ctx.intent(),
                    ctx.message(), ctx.page(), retryCaps, ctx.clock()
            );
            SessionHistorySnapshot sessionSnap = loadContinuousSessionContext(claimed.tenantId(), claimed.userId(), claimed.sessionId(), retryCaps);
            RecallSnapshot retrySnap = memoryEngine.prepare(
                    retryCtx, sessionSnap.summary(), sessionSnap.recent(), sessionSnap.workingState(), sessionSnap.assistantSeqToTurnId()
            );
            if (!leaseCheck.getAsBoolean()) {
                throw new StepPlannerClient.StepCallException("LEASE_LOST", "轮次租约已失效，停止重试", false, ex);
            }
            budget.incrementRetries();
            return turnCoordinator.executeLoop(retryCtx, retrySnap, budget, leaseCheck);
        }
    }

    private ClaimedTurn claimNext() {
        return transactionTemplate.execute(status -> {
            List<ClaimedTurn> rows = jdbcTemplate.query(
                    """
                    SELECT id, session_id, tenant_id, user_id, expected_version, mode, intent,
                           attempt, deadline, input_cipher
                    FROM memory_v2.turn
                    WHERE state = 'QUEUED'
                       OR (state = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP)
                    ORDER BY created_at ASC, id ASC
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                    """,
                    (rs, rowNum) -> new ClaimedTurn(
                            rs.getObject("id", UUID.class),
                            rs.getObject("session_id", UUID.class),
                            rs.getString("tenant_id"),
                            rs.getString("user_id"),
                            rs.getInt("expected_version"),
                            rs.getString("mode"),
                            rs.getString("intent"),
                            rs.getInt("attempt") + 1,
                            rs.getTimestamp("deadline").toInstant(),
                            rs.getString("input_cipher")
                    )
            );
            if (rows.isEmpty()) {
                return null;
            }
            ClaimedTurn claimed = rows.getFirst();
            Instant leaseUntil = Instant.now().plusSeconds(properties.getV2().getLeaseSeconds());
            jdbcTemplate.update(
                    """
                    UPDATE memory_v2.turn
                    SET state = 'RUNNING', attempt = ?, lease_until = ?, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """,
                    claimed.attempt(), Timestamp.from(leaseUntil), claimed.turnId()
            );
            return claimed;
        });
    }

    private boolean renewLease(ClaimedTurn claimed) {
        Instant leaseUntil = Instant.now().plusSeconds(properties.getV2().getLeaseSeconds());
        int updated = jdbcTemplate.update(
                """
                UPDATE memory_v2.turn
                SET lease_until = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state = 'RUNNING' AND attempt = ?
                  AND lease_until > CURRENT_TIMESTAMP AND deadline > CURRENT_TIMESTAMP
                """,
                Timestamp.from(leaseUntil), claimed.turnId(), claimed.attempt()
        );
        return updated == 1;
    }

    private SessionHistorySnapshot loadContinuousSessionContext(String tenantId, String userId, UUID sessionId, List<String> currentCaps) {
        List<SessionMeta> metas = jdbcTemplate.query(
                "SELECT covered_seq, working_state::text AS ws_text FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ?",
                (rs, rowNum) -> new SessionMeta(rs.getInt("covered_seq"), rs.getString("ws_text")),
                tenantId, userId, sessionId
        );
        if (metas.isEmpty()) {
            return new SessionHistorySnapshot("", List.of(), WorkingStateV2.empty(), Map.of());
        }
        SessionMeta meta = metas.getFirst();
        WorkingStateV2 rawWs = objectMapper.readValue(meta.wsText(), WorkingStateV2.class);
        WorkingStateV2 sanitizedWs = subjectAccessGuard.sanitizeWorkingState(tenantId, userId, rawWs, currentCaps);

        String summary = "";
        if (meta.coveredSeq() > 0) {
            List<String> sums = jdbcTemplate.query(
                    """
                    SELECT body_cipher FROM memory_v2.summary
                    WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND kind = 'ROLLING' AND status = 'ACTIVE'
                      AND through_seq = ?
                    ORDER BY source_version DESC LIMIT 1
                    """,
                    (rs, rowNum) -> cipherService.decrypt(rs.getString("body_cipher")),
                    tenantId, userId, sessionId, meta.coveredSeq()
            );
            if (!sums.isEmpty()) {
                summary = sums.getFirst();
            }
        }

        // 连续原文：加载 covered_seq 之后的全部未删除消息，并通过统一权限门禁屏蔽失效/撤权业务明细
        List<RawMsgRow> rawMsgs = jdbcTemplate.query(
                """
                SELECT seq, role, content_cipher, card_ref, turn_id
                FROM memory_v2.message
                WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND seq > ? AND deleted_at IS NULL
                ORDER BY seq ASC
                """,
                (rs, rowNum) -> new RawMsgRow(
                        rs.getInt("seq"),
                        rs.getString("role"),
                        rs.getString("content_cipher"),
                        rs.getObject("card_ref", UUID.class),
                        rs.getObject("turn_id", UUID.class)
                ),
                tenantId, userId, sessionId, meta.coveredSeq()
        );

        List<UUID> cardRefs = rawMsgs.stream().map(RawMsgRow::cardRef).filter(Objects::nonNull).toList();
        Map<UUID, Boolean> validMap = subjectAccessGuard.checkEvidenceValidity(tenantId, userId, cardRefs);
        java.util.Set<UUID> capabilityRestricted = subjectAccessGuard.findCapabilityRestrictedTurns(
                tenantId, userId,
                rawMsgs.stream().filter(m -> "assistant".equals(m.role())).map(RawMsgRow::turnId).filter(Objects::nonNull).toList(),
                currentCaps
        );
        List<HistoryMessageDto> recent = new ArrayList<>();
        Map<Integer, UUID> assistantSeqToTurnId = new java.util.HashMap<>();
        for (RawMsgRow m : rawMsgs) {
            if ("assistant".equals(m.role()) && m.turnId() != null) {
                assistantSeqToTurnId.put(m.seq(), m.turnId());
            }
            String text;
            if (m.cardRef() != null && !Boolean.TRUE.equals(validMap.get(m.cardRef()))) {
                text = SubjectAccessGuard.REDACTED_MESSAGE_PLACEHOLDER;
            } else if ("assistant".equals(m.role()) && m.turnId() != null && capabilityRestricted.contains(m.turnId())) {
                text = SubjectAccessGuard.CAPABILITY_REDACTED_PLACEHOLDER;
            } else {
                text = cipherService.decrypt(m.contentCipher());
            }
            recent.add(new HistoryMessageDto(m.seq(), m.role(), text));
        }
        return new SessionHistorySnapshot(summary, recent, sanitizedWs, assistantSeqToTurnId);
    }

    private boolean turnTableExists() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.turn')", String.class);
        return reg != null;
    }

    private record ClaimedTurn(
            UUID turnId, UUID sessionId, String tenantId, String userId,
            int expectedVersion, String mode, String intent, int attempt,
            Instant deadline, String inputCipher
    ) {}

    private record ExpiredRow(UUID id, UUID sessionId, String tenantId, String userId, int attempt) {}

    private record RawMsgRow(int seq, String role, String contentCipher, UUID cardRef, UUID turnId) {}
    private record SessionMeta(int coveredSeq, String wsText) {}
    private record SessionHistorySnapshot(String summary, List<HistoryMessageDto> recent, WorkingStateV2 workingState, Map<Integer, UUID> assistantSeqToTurnId) {}
}
