package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.engine.CapabilityKinds;
import com.ebpm.memory.v2.engine.MemoryEngine;
import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.gateway.TicketGateway;
import com.ebpm.memory.v2.model.V2Dtos.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import tools.jackson.core.type.TypeReference;

/**
 * 轮次接收、状态查询、取消与临时对话同步执行协调器（事务 A 与受控只读/取消事务）。
 */
@Service
public class TurnCoordinator {

    public static final class TurnExecutionBudget {
        private int remainingPlannings;
        private int remainingReads;
        private final Instant deadline;
        private String lastNormalizedLookup;
        private int executedSteps;
        private int retries;
        private long measuredTokens;
        private long estimatedTokens;

        public TurnExecutionBudget(int maxPlannings, int maxReads, Instant deadline) {
            this.remainingPlannings = maxPlannings;
            this.remainingReads = maxReads;
            this.deadline = deadline;
        }

        public int remainingPlannings() { return remainingPlannings; }
        public void consumePlanning() { remainingPlannings--; }
        public int remainingReads() { return remainingReads; }
        public void consumeRead() { remainingReads--; }
        public Instant deadline() { return deadline; }
        public String lastNormalizedLookup() { return lastNormalizedLookup; }
        public void setLastNormalizedLookup(String sig) { this.lastNormalizedLookup = sig; }
        public int executedSteps() { return executedSteps; }
        public int retries() { return retries; }
        public void incrementRetries() { retries++; }
        public long measuredTokens() { return measuredTokens; }
        public long estimatedTokens() { return estimatedTokens; }
        public void recordStepUsage(Integer inputTokens, String tokenBasis) {
            executedSteps++;
            if (inputTokens == null || inputTokens <= 0) {
                return;
            }
            if ("MEASURED".equalsIgnoreCase(tokenBasis)) {
                measuredTokens += inputTokens;
            } else {
                estimatedTokens += inputTokens;
            }
        }
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;
    private final EbpmProperties properties;
    private final CapabilityRegistry capabilityRegistry;
    private final MemoryEngine memoryEngine;
    private final StepPlannerClient stepPlannerClient;
    private final TicketGateway ticketGateway;
    private final SubjectAccessGuard subjectAccessGuard;
    private final V2OperationalService operationalService;

    public TurnCoordinator(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper,
            EbpmProperties properties,
            CapabilityRegistry capabilityRegistry,
            MemoryEngine memoryEngine,
            StepPlannerClient stepPlannerClient,
            TicketGateway ticketGateway,
            SubjectAccessGuard subjectAccessGuard) {
        this(jdbcTemplate, transactionTemplate, cipherService, objectMapper, properties, capabilityRegistry,
                memoryEngine, stepPlannerClient, ticketGateway, subjectAccessGuard, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TurnCoordinator(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper,
            EbpmProperties properties,
            CapabilityRegistry capabilityRegistry,
            MemoryEngine memoryEngine,
            StepPlannerClient stepPlannerClient,
            TicketGateway ticketGateway,
            SubjectAccessGuard subjectAccessGuard,
            @org.springframework.beans.factory.annotation.Autowired(required = false) V2OperationalService operationalService) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.capabilityRegistry = capabilityRegistry;
        this.memoryEngine = memoryEngine;
        this.stepPlannerClient = stepPlannerClient;
        this.ticketGateway = ticketGateway;
        this.subjectAccessGuard = subjectAccessGuard;
        this.operationalService = operationalService;
    }

    public ReceiptDto submitTurn(UserContext actor, String idempotencyKey, TurnRequestDto req) {
        validateIdempotencyKey(idempotencyKey);
        validateTurnRequest(req);
        ensureV2SchemaReady();

        String canonicalJson = objectMapper.writeValueAsString(req);
        String bodyHash = cipherService.digestBody(canonicalJson);
        ReceiptDto alreadyAccepted = findExistingTurnByKey(actor, idempotencyKey.trim(), bodyHash);
        if (alreadyAccepted != null) {
            return alreadyAccepted;
        }
        boolean writesAccepted = operationalService != null
                ? operationalService.isWritesAccepted(actor == null ? null : actor.tenantId())
                : properties.getV2().isAcceptNewWrites();
        if (!writesAccepted) {
            throw V2ApiException.unavailable("SERVICE_FROZEN", "服务当前处于只读回退状态，已停止接收新请求，已受理轮次将继续处理", true);
        }
        String cipherInput = cipherService.encrypt(canonicalJson);

        try {
            return transactionTemplate.execute(status -> doSubmitInTx(actor, idempotencyKey.trim(), bodyHash, cipherInput, req));
        } catch (V2ApiException ex) {
            if (ex.getStatus().value() == 429 && operationalService != null) {
                operationalService.incrementRateLimitedCounter();
            }
            throw ex;
        } catch (DataIntegrityViolationException ex) {
            // 并发重复提交同一新会话或同一键时，回滚后重新读取胜出记录
            ReceiptDto existing = findExistingTurnByKey(actor, idempotencyKey.trim(), bodyHash);
            if (existing != null) {
                return existing;
            }
            throw V2ApiException.conflict("SESSION_BUSY", "同一会话存在冲突的并发请求，请刷新后重试");
        }
    }

    private ReceiptDto doSubmitInTx(
            UserContext actor,
            String requestKey,
            String bodyHash,
            String cipherInput,
            TurnRequestDto req) {
        if (operationalService != null && actor != null) {
            operationalService.lockTenantQuotaInCurrentTx(actor.tenantId());
        }
        UUID sessionId = req.sessionId();
        if (sessionId == null) {
            ReceiptDto existing = findExistingTurnByKey(actor, requestKey, bodyHash);
            if (existing != null) {
                return existing;
            }
            if (operationalService != null && actor != null) {
                operationalService.enforceWriteRateAndQuotaInCurrentTx(actor.tenantId(), actor.userId(), true);
            }
            sessionId = UUID.randomUUID();
            jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.session (
                        id, tenant_id, user_id, title, version, last_seq, covered_seq, working_state, archive_state, archive_epoch
                    ) VALUES (?, ?, ?, ?, 0, 0, 0, '{}'::jsonb, 'ACTIVE', 0)
                    """,
                    sessionId, actor.tenantId(), actor.userId(), cipherService.encryptNullable("新对话")
            );
        } else {
            // 先锁会话行再复查幂等记录，避免已有会话并发重复发送误报 SESSION_BUSY
            List<SessionState> rows = jdbcTemplate.query(
                    "SELECT version, active_turn_id FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ? FOR UPDATE",
                    (rs, rowNum) -> new SessionState(rs.getInt("version"), rs.getObject("active_turn_id", UUID.class)),
                    actor.tenantId(), actor.userId(), sessionId
            );
            ReceiptDto existing = findExistingTurnByKey(actor, requestKey, bodyHash);
            if (existing != null) {
                return existing;
            }
            if (rows.isEmpty()) {
                throw V2ApiException.notFound("会话不存在或无权访问");
            }
            SessionState session = rows.getFirst();
            if (session.activeTurnId() != null) {
                throw V2ApiException.conflict("SESSION_BUSY", "当前会话有正在执行的轮次，请等待完成或先取消");
            }
            if (!Objects.equals(session.version(), req.expectedSessionVersion())) {
                throw V2ApiException.conflict("VERSION_CONFLICT", "会话版本已变更，请刷新后重新提交");
            }
            if (operationalService != null && actor != null) {
                operationalService.enforceWriteRateAndQuotaInCurrentTx(actor.tenantId(), actor.userId(), true);
            }
        }

        UUID turnId = UUID.randomUUID();
        Instant deadline = Instant.now().plusSeconds(properties.getV2().getTurnBudgetSeconds());
        jdbcTemplate.update(
                """
                INSERT INTO memory_v2.turn (
                    id, session_id, tenant_id, user_id, operation, request_key, body_hash,
                    expected_version, mode, intent, state, attempt, deadline, input_cipher
                ) VALUES (?, ?, ?, ?, 'TURN_SUBMIT', ?, ?, ?, ?, ?, 'QUEUED', 0, ?, ?)
                """,
                turnId, sessionId, actor.tenantId(), actor.userId(), requestKey, bodyHash,
                req.expectedSessionVersion(), req.mode(), req.intent(), Timestamp.from(deadline), cipherInput
        );

        jdbcTemplate.update(
                """
                UPDATE memory_v2.session
                SET active_turn_id = ?,
                    archive_state = CASE WHEN archive_state IN ('ARCHIVING', 'READY', 'ERROR') THEN 'ACTIVE' ELSE archive_state END,
                    updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = ? AND user_id = ? AND id = ?
                """,
                turnId, actor.tenantId(), actor.userId(), sessionId
        );

        return new ReceiptDto(turnId, sessionId, 1000);
    }

    private ReceiptDto findExistingTurnByKey(UserContext actor, String requestKey, String bodyHash) {
        List<ExistingTurn> rows = jdbcTemplate.query(
                "SELECT id, session_id, body_hash FROM memory_v2.turn WHERE tenant_id = ? AND user_id = ? AND operation = 'TURN_SUBMIT' AND request_key = ?",
                (rs, rowNum) -> new ExistingTurn(
                        rs.getObject("id", UUID.class),
                        rs.getObject("session_id", UUID.class),
                        rs.getString("body_hash")
                ),
                actor.tenantId(), actor.userId(), requestKey
        );
        if (rows.isEmpty()) {
            return null;
        }
        ExistingTurn row = rows.getFirst();
        if (!row.bodyHash().equals(bodyHash)) {
            throw V2ApiException.conflict("KEY_REUSED", "同一 Idempotency-Key 不能用于不同的请求内容");
        }
        return new ReceiptDto(row.turnId(), row.sessionId(), 1000);
    }

    public TurnStatusDto getTurnStatus(UserContext actor, UUID turnId) {
        ensureV2SchemaReady();
        List<TurnRow> rows = jdbcTemplate.query(
                """
                SELECT id, session_id, state, result_json::text AS result_text, error_code, error_message
                FROM memory_v2.turn
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                (rs, rowNum) -> new TurnRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("session_id", UUID.class),
                        rs.getString("state"),
                        rs.getString("result_text"),
                        rs.getString("error_code"),
                        rs.getString("error_message")
                ),
                turnId, actor.tenantId(), actor.userId()
        );
        if (rows.isEmpty()) {
            throw V2ApiException.notFound("轮次不存在或无权访问");
        }
        TurnRow row = rows.getFirst();
        return switch (row.state()) {
            case "QUEUED", "RUNNING" -> new TurnStatusDto(row.id(), row.sessionId(), row.state(), 1500, null, null);
            case "CANCELLED" -> new TurnStatusDto(row.id(), row.sessionId(), "CANCELLED", null, null, null);
            case "FAILED" -> new TurnStatusDto(
                    row.id(), row.sessionId(), "FAILED", null, null,
                    new ErrorDto(
                            row.errorCode() != null ? row.errorCode() : "TURN_FAILED",
                            row.errorMessage() != null ? row.errorMessage() : "轮次执行失败",
                            false, UUID.randomUUID()
                    )
            );
            case "COMPLETED" -> {
                ResultDto result = objectMapper.readValue(row.resultText(), ResultDto.class);
                ResultDto revalidated = revalidatePermissionOnRead(actor, row.id(), result);
                yield new TurnStatusDto(row.id(), row.sessionId(), "COMPLETED", null, revalidated, null);
            }
            default -> throw V2ApiException.unavailable("INVALID_STATE", "轮次状态异常", false);
        };
    }

    public CancelledDto cancelTurn(UserContext actor, UUID turnId, String idempotencyKey) {
        validateIdempotencyKey(idempotencyKey);
        ensureV2SchemaReady();
        String key = idempotencyKey.trim();
        String bodyHash = cipherService.digestBody("CANCEL:" + turnId);

        return transactionTemplate.execute(status -> {
            int inserted = jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.request_receipt (
                        id, tenant_id, user_id, operation, request_key, body_hash, response_status, result_json, expires_at
                    ) VALUES (?, ?, ?, 'CANCEL_TURN', ?, ?, 0, '{}'::jsonb, ?)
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
                        WHERE tenant_id = ? AND user_id = ? AND operation = 'CANCEL_TURN' AND request_key = ?
                        FOR UPDATE
                        """,
                        (rs, rowNum) -> new ReceiptRow(
                                rs.getString("body_hash"),
                                rs.getInt("response_status"),
                                rs.getString("result_text")
                        ),
                        actor.tenantId(), actor.userId(), key
                ).stream().findFirst().orElseThrow(() ->
                        V2ApiException.conflict("KEY_REUSED", "取消幂等回执冲突，请使用新的 Idempotency-Key 重试"));
                if (!bodyHash.equals(r.bodyHash())) {
                    throw V2ApiException.conflict("KEY_REUSED", "同一 Idempotency-Key 不能用于取消不同的轮次");
                }
                if (r.responseStatus() != 200) {
                    throw V2ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "相同取消请求正在处理中，请稍后重试");
                }
                return objectMapper.readValue(r.resultText(), CancelledDto.class);
            }

            List<TurnRow> rows = jdbcTemplate.query(
                    """
                    SELECT id, session_id, state
                    FROM memory_v2.turn
                    WHERE id = ? AND tenant_id = ? AND user_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new TurnRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("session_id", UUID.class),
                            rs.getString("state"),
                            null, null, null
                    ),
                    turnId, actor.tenantId(), actor.userId()
            );
            if (rows.isEmpty()) {
                throw V2ApiException.notFound("轮次不存在或无权访问");
            }
            TurnRow turn = rows.getFirst();
            if ("COMPLETED".equals(turn.state()) || "FAILED".equals(turn.state())) {
                throw V2ApiException.conflict("TURN_ALREADY_FINISHED", "该轮次已进入终态，无法取消");
            }

            if (!"CANCELLED".equals(turn.state())) {
                jdbcTemplate.query(
                        "SELECT id FROM memory_v2.session WHERE tenant_id = ? AND user_id = ? AND id = ? FOR UPDATE",
                        (rs, rowNum) -> rs.getObject(1, UUID.class),
                        actor.tenantId(), actor.userId(), turn.sessionId()
                );
                jdbcTemplate.update(
                        """
                        UPDATE memory_v2.turn
                        SET state = 'CANCELLED', input_cipher = '', lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND tenant_id = ? AND user_id = ?
                        """,
                        turnId, actor.tenantId(), actor.userId()
                );
                jdbcTemplate.update(
                        "UPDATE memory_v2.session SET active_turn_id = NULL, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND id = ? AND active_turn_id = ?",
                        actor.tenantId(), actor.userId(), turn.sessionId(), turnId
                );
            }

            CancelledDto dto = new CancelledDto(turnId, turn.sessionId(), "CANCELLED");
            jdbcTemplate.update(
                    """
                    UPDATE memory_v2.request_receipt
                    SET response_status = 200, result_json = CAST(? AS jsonb)
                    WHERE tenant_id = ? AND user_id = ? AND operation = 'CANCEL_TURN' AND request_key = ?
                    """,
                    objectMapper.writeValueAsString(dto),
                    actor.tenantId(), actor.userId(), key
            );
            return dto;
        });
    }

    /**
     * 临时单轮同步执行：严禁读个人记忆/历史，严禁写入任何数据库表或追踪正文。
     */
    public PrivateResultDto executePrivateTurn(UserContext actor, PrivateRequestDto req) {
        if (!properties.getPrivateMode().isEnabled() || !properties.getPrivateMode().isBizZeroRetentionVerified()) {
            throw V2ApiException.unprocessable("PRIVATE_MODE_UNAVAILABLE", "当前环境未确认无留存策略，临时对话不可用（不降级为普通会话）");
        }
        if (req == null || req.message() == null || req.message().isBlank() || req.message().length() > 12000) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "临时请求 message 不能为空且长度不得超过 12000");
        }
        if (req.intent() == null || (!"AUTO".equals(req.intent()) && !"TICKETS".equals(req.intent()))) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "intent 仅支持 AUTO 或 TICKETS");
        }
        validatePage(req.page());
        if (operationalService != null && actor != null) {
            operationalService.enforceWriteRateAndQuota(actor.tenantId(), actor.userId(), false);
        }

        List<String> caps = capabilityRegistry.resolveCapabilities(actor, "PRIVATE");
        SubjectAccessGuard.PrincipalState principal = subjectAccessGuard.loadPrincipalState(actor.tenantId(), actor.userId());
        ZoneId zoneId = (principal != null && principal.zoneId() != null && !principal.zoneId().isBlank())
                ? ZoneId.of(principal.zoneId())
                : ZoneId.of("Asia/Shanghai");
        TurnContext ctx = new TurnContext(
                actor.tenantId(), actor.userId(), actor.displayName(), actor.allowedDepts(),
                zoneId, 1L, 1L,
                null, 0, null,
                "PRIVATE", req.intent(), req.message().trim(),
                req.page() != null ? req.page() : new PageDto(null, null, null, null, null),
                caps, Clock.systemUTC()
        );

        RecallSnapshot snap = memoryEngine.prepare(ctx, "", List.of(), WorkingStateV2.empty());
        Instant deadline = Instant.now().plusSeconds(properties.getV2().getTurnBudgetSeconds());
        TurnExecutionBudget budget = new TurnExecutionBudget(4, 3, deadline);
        long startedAt = System.nanoTime();
        TurnDelta delta;
        try {
            delta = executeLoop(ctx, snap, budget, () -> true);
            if (operationalService != null) {
                long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
                long estToks = budget.estimatedTokens();
                if (budget.measuredTokens() == 0 && estToks == 0) {
                    estToks = Math.max(1L, (req.message().length() + (delta.text() == null ? 0 : delta.text().length())) / 3L);
                }
                operationalService.recordTurnExecution(
                        "PRIVATE", "COMPLETED", durationMs,
                        budget.executedSteps(), budget.retries(), budget.measuredTokens(), estToks
                );
            }
        } catch (StepPlannerClient.StepCallException ex) {
            if (operationalService != null) {
                long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
                long estToks = budget.estimatedTokens();
                if (budget.measuredTokens() == 0 && estToks == 0) {
                    estToks = Math.max(1L, req.message().length() / 3L);
                }
                operationalService.recordTurnExecution(
                        "PRIVATE", "FAILED", durationMs,
                        budget.executedSteps(), budget.retries(), budget.measuredTokens(), estToks
                );
            }
            throw V2ApiException.unavailable(ex.getCode(), ex.getMessage(), ex.isRetryable());
        }

        return new PrivateResultDto(
                delta.kind(),
                delta.verdict(),
                delta.text(),
                delta.evidence(),
                delta.proofs()
        );
    }

    /**
     * 通用受控单步规划循环（供 TurnWorker 与 PRIVATE 同步路径共用，最多 4 次规划、3 次只读）。
     */
    public TurnDelta executeLoop(TurnContext ctx, RecallSnapshot snap, Instant deadline) {
        return executeLoop(ctx, snap, new TurnExecutionBudget(4, 3, deadline), () -> true);
    }

    /**
     * 通用受控单步规划循环（供 TurnWorker 与 PRIVATE 同步路径共用，单轮共享 4 次规划、3 次只读及整轮时间预算）。
     */
    public TurnDelta executeLoop(
            TurnContext ctx,
            RecallSnapshot snap,
            TurnExecutionBudget budget,
            BooleanSupplier leaseCheck) {
        Resolution finalResolution = null;
        TurnContext current = ctx;

        while (budget.remainingPlannings() > 0) {
            if (Instant.now().isAfter(budget.deadline())) {
                throw new StepPlannerClient.StepCallException("TURN_TIMEOUT", "轮次执行超出总预算时限", false, null);
            }
            if (!leaseCheck.getAsBoolean()) {
                throw new StepPlannerClient.StepCallException("LEASE_LOST", "轮次租约已失效，停止执行", false, null);
            }
            // 每步规划前重读当前启用能力并只收窄：能力一旦收窄，同步重过滤历史消息与工作状态
            List<String> prevCaps = current.capabilities();
            current = refreshCapabilities(current);
            if (current.capabilities().size() < prevCaps.size() || !current.capabilities().containsAll(prevCaps)) {
                reconcileNarrowedContext(current, snap);
            }
            List<String> activeFilterTokens = formatActiveFilters(snap.workingState().activeFilters());
            PageDto pageForStep = sanitizePageForModel(current.page(), current.capabilities());

            int currentStep = Math.min(4, Math.max(1, 5 - budget.remainingPlannings()));
            budget.consumePlanning();

            StepRequestDto stepReq = new StepRequestDto(
                    UUID.randomUUID(),
                    currentStep,
                    ctx.mode(),
                    ctx.intent(),
                    ctx.message(),
                    pageForStep,
                    snap.summary(),
                    snap.recent(),
                    snap.workingState().focusTicketIds(),
                    activeFilterTokens,
                    filterSourcesByCapability(snap.sourcesForModel(), current.capabilities()),
                    filterObservationsByCapability(snap.observations(), current.capabilities()),
                    properties.getV2().getPythonProfile(),
                    properties.getV2().getInputTokenLimit(),
                    "PRIVATE".equals(ctx.mode()) ? 0 : properties.getV2().getPushTokenLimit(),
                    OffsetDateTime.ofInstant(budget.deadline(), ZoneOffset.UTC).toString(),
                    current.capabilities(),
                    "PRIVATE".equals(ctx.mode()) || snap.workingState().pending() == null
                            ? null
                            : new PendingQuestionDto(snap.workingState().pending().missing(), snap.workingState().pending().question())
            );

            StepResponseDto stepResp = stepPlannerClient.decideStep(stepReq);
            budget.recordStepUsage(stepResp.inputTokens(), stepResp.meter());
            if (Instant.now().isAfter(budget.deadline())) {
                throw new StepPlannerClient.StepCallException("TURN_TIMEOUT", "轮次执行超出总预算时限", false, null);
            }
            if (!leaseCheck.getAsBoolean()) {
                throw new StepPlannerClient.StepCallException("LEASE_LOST", "轮次租约已失效，停止执行", false, null);
            }

            Resolution resolution = memoryEngine.resolve(current, snap, stepResp, budget.remainingReads());

            if (resolution instanceof ContinueLookup lookup) {
                String sig = lookup.actionType() + "|" + lookup.lookupKind() + "|" + lookup.query() + "|" + lookup.flowId() + "|" + lookup.flowName();
                if (sig.equals(budget.lastNormalizedLookup()) || budget.remainingReads() <= 0) {
                    finalResolution = new Clarify(
                            "FLOW",
                            "多次检索未能确定唯一对象，请补充具体的流程名称或编号。",
                            null,
                            "多次检索未能确定唯一对象，请补充具体的流程名称或编号。"
                    );
                    break;
                }
                budget.setLastNormalizedLookup(sig);
                budget.consumeRead();
                int obsStep = Math.min(3, snap.observations().size() + 1);
                memoryEngine.lookup(current, snap, obsStep, lookup);
                if (budget.remainingPlannings() <= 0) {
                    finalResolution = new Clarify(
                            "TASK",
                            "已达到单轮规划上限，请补充更明确的查询对象与范围。",
                            null,
                            "已达到单轮规划上限，请补充更明确的查询对象与范围。"
                    );
                    break;
                }
                continue;
            }

            finalResolution = resolution;
            break;
        }

        if (finalResolution == null) {
            finalResolution = new Notice("UNSUPPORTED", "已达到单轮规划次数上限，未能收敛到可执行查询。", List.of());
        }

        ExecutionOutcome outcome = null;
        if (finalResolution instanceof ExecuteQuery eq) {
            TicketGateway.TicketQueryResult qr;
            try {
                qr = ticketGateway.query(eq.criteria());
            } catch (RuntimeException ex) {
                qr = new TicketGateway.TicketQueryResult(
                        TicketGateway.QueryOutcome.UNAVAILABLE,
                        ticketGateway.sourceType(),
                        "unavailable",
                        OffsetDateTime.now(current.clock().withZone(current.zoneId())),
                        null,
                        List.of(),
                        "SOURCE_UNAVAILABLE",
                        "业务工单数据源读取失败，暂不可用"
                );
            }
            outcome = new ExecutionOutcome(UUID.randomUUID(), qr);
        }

        return memoryEngine.finish(current, snap, finalResolution, outcome);
    }

    private void reconcileNarrowedContext(TurnContext current, RecallSnapshot snap) {
        if (snap.summary() != null && !snap.summary().isBlank()) {
            throw new StepPlannerClient.StepCallException(
                    "CAPABILITY_CHANGED", "执行期间能力发生收窄且存在无法重新核验的历史摘要，已中止本轮", false, null
            );
        }
        try {
            List<HistoryMessageDto> nextRecent = snap.recent();
            if (!snap.assistantSeqToTurnId().isEmpty() && !snap.recent().isEmpty()) {
                java.util.Set<UUID> restricted = subjectAccessGuard.findCapabilityRestrictedTurns(
                        current.tenantId(), current.userId(),
                        snap.assistantSeqToTurnId().values(), current.capabilities()
                );
                if (!restricted.isEmpty()) {
                    List<HistoryMessageDto> filtered = new ArrayList<>(snap.recent().size());
                    for (HistoryMessageDto m : snap.recent()) {
                        UUID tid = "assistant".equals(m.role()) ? snap.assistantSeqToTurnId().get(m.seq()) : null;
                        if (tid != null && restricted.contains(tid)) {
                            filtered.add(new HistoryMessageDto(m.seq(), m.role(), SubjectAccessGuard.CAPABILITY_REDACTED_PLACEHOLDER));
                        } else {
                            filtered.add(m);
                        }
                    }
                    nextRecent = filtered;
                }
            }
            WorkingStateV2 nextWs = subjectAccessGuard.sanitizeWorkingState(
                    current.tenantId(), current.userId(), snap.workingState(), current.capabilities()
            );
            snap.refreshContext(nextRecent, nextWs);
        } catch (StepPlannerClient.StepCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new StepPlannerClient.StepCallException(
                    "CAPABILITY_CHANGED", "执行期间能力发生收窄，重新核验历史失败，已中止本轮", false, ex
            );
        }
    }

    private static PageDto sanitizePageForModel(PageDto page, List<String> caps) {
        if (page == null) {
            return new PageDto(null, null, null, null, null);
        }
        if (caps != null && caps.contains(CapabilityKinds.TICKETS_LIST)) {
            return page;
        }
        return new PageDto(page.flowId(), page.stageId(), page.dateField(), page.period(), null);
    }

    private TurnContext refreshCapabilities(TurnContext ctx) {
        if (capabilityRegistry == null) {
            return ctx;
        }
        List<String> fresh = capabilityRegistry.resolveCapabilities(
                new UserContext(ctx.tenantId(), ctx.userId(), ctx.displayName(), ctx.allowedDepts()),
                ctx.mode()
        );
        return ctx.withCapabilities(CapabilityKinds.intersect(ctx.capabilities(), fresh));
    }

    private static List<SourceDto> filterSourcesByCapability(List<SourceDto> sources, List<String> caps) {
        List<SourceDto> out = new ArrayList<>();
        for (SourceDto src : sources) {
            String cap = CapabilityKinds.forSourceKind(src.kind());
            if (cap == null || caps.contains(cap)) {
                out.add(src);
            }
        }
        return out;
    }

    private static List<ObservationDto> filterObservationsByCapability(List<ObservationDto> observations, List<String> caps) {
        List<ObservationDto> out = new ArrayList<>();
        for (ObservationDto obs : observations) {
            List<SourceDto> items = filterSourcesByCapability(obs.items() == null ? List.of() : obs.items(), caps);
            String match = items.isEmpty() ? "EMPTY" : (items.size() == 1 ? "EXACT" : "CANDIDATES");
            out.add(new ObservationDto(obs.step(), obs.action(), items, match));
        }
        return out;
    }

    private ResultDto revalidatePermissionOnRead(UserContext actor, UUID turnId, ResultDto result) {
        // 重读历史结果时按证明字段与工单指标复核当前能力，已关闭则隐藏原文（与工单撤权处理一致）
        List<String> currentCaps = capabilityRegistry.resolveCapabilities(actor, "NORMAL");
        if (!SubjectAccessGuard.isResultReadable(result, currentCaps)) {
            return new ResultDto(
                    List.of(),
                    result.sessionVersion(),
                    "NOTICE",
                    "UNAVAILABLE",
                    "当前账户已关闭该类资料的读取能力，原回答内容已隐藏。",
                    null,
                    null,
                    null
            );
        }
        if (!"TICKETS".equals(result.kind()) || result.evidence() == null) {
            return new ResultDto(
                    result.sourceRefs(),
                    result.sessionVersion(),
                    result.kind(),
                    result.verdict(),
                    cipherService.decryptIfEncrypted(result.text()),
                    result.evidence(),
                    decryptProposal(result.proposal()),
                    result.proofs()
            );
        }
        SubjectAccessGuard.EvidenceRecord evAccess = subjectAccessGuard.loadAuthorizedEvidence(
                actor.tenantId(), actor.userId(), result.evidence().queryRef()
        );
        if (!evAccess.valid()) {
            return new ResultDto(
                    List.of(),
                    result.sessionVersion(),
                    "NOTICE",
                    "UNAVAILABLE",
                    "账号权限或证据时效已变更，原业务明细已隐藏，请重新发起查询核实。",
                    null,
                    null,
                    null
            );
        }
        List<TicketRowDto> decryptedRows = (evAccess.rowsCipher() != null && !evAccess.rowsCipher().isEmpty())
                ? objectMapper.readValue(cipherService.decrypt(evAccess.rowsCipher()), new TypeReference<>() {})
                : List.of();

        List<String> texts = jdbcTemplate.query(
                "SELECT content_cipher FROM memory_v2.message WHERE tenant_id = ? AND user_id = ? AND turn_id = ? AND role = 'assistant' AND deleted_at IS NULL LIMIT 1",
                (rs, rowNum) -> cipherService.decrypt(rs.getString(1)),
                actor.tenantId(), actor.userId(), turnId
        );
        String hydratedText = texts.isEmpty() ? cipherService.decryptIfEncrypted(result.text()) : texts.getFirst();
        EvidenceDto hydratedEv = new EvidenceDto(
                result.evidence().queryRef(),
                result.evidence().source(),
                result.evidence().asOf(),
                result.evidence().scope(),
                result.evidence().filterDisplay(),
                result.evidence().ruleVersion(),
                result.evidence().total(),
                decryptedRows.size(),
                decryptedRows
        );
        return new ResultDto(
                result.sourceRefs(),
                result.sessionVersion(),
                result.kind(),
                result.verdict(),
                hydratedText,
                hydratedEv,
                decryptProposal(result.proposal()),
                result.proofs()
        );
    }

    private ProposalDto decryptProposal(ProposalDto p) {
        if (p == null) {
            return null;
        }
        return new ProposalDto(
                p.proposalId(),
                p.operation(),
                p.memoryType(),
                p.key(),
                p.scope(),
                cipherService.decryptIfEncrypted(p.oldValue()),
                cipherService.decryptIfEncrypted(p.newValue()),
                cipherService.decryptIfEncrypted(p.sourceExcerpt()),
                p.expectedMemoryVersion(),
                p.expiresAt()
        );
    }

    private static List<String> formatActiveFilters(java.util.Map<String, Object> activeFilters) {
        if (activeFilters == null || activeFilters.isEmpty()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        activeFilters.forEach((k, v) -> {
            if (v != null && !String.valueOf(v).isBlank() && list.size() < 12) {
                list.add(k + "=" + v);
            }
        });
        return list;
    }

    static void validateIdempotencyKey(String key) {
        if (key == null || key.trim().length() < 16 || key.trim().length() > 128) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "请求头 Idempotency-Key 长度必须在 16 至 128 之间");
        }
    }

    private void validateTurnRequest(TurnRequestDto req) {
        if (req == null) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "请求体不能为空");
        }
        if (req.expectedSessionVersion() == null || req.expectedSessionVersion() < 0) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "expectedSessionVersion 必须为非负整数");
        }
        if (req.sessionId() == null && req.expectedSessionVersion() != 0) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "首次创建会话时 expectedSessionVersion 必须为 0");
        }
        if (!"NORMAL".equals(req.mode()) && !"READ_ONLY".equals(req.mode())) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "mode 仅支持 NORMAL 或 READ_ONLY");
        }
        if (!"AUTO".equals(req.intent()) && !"TICKETS".equals(req.intent())) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "intent 仅支持 AUTO 或 TICKETS");
        }
        if (req.message() == null || req.message().isBlank() || req.message().length() > 12000) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "message 不能为空且不超过 12000 字符");
        }
        validatePage(req.page());
    }

    private static void validatePage(PageDto page) {
        if (page == null) {
            return;
        }
        if (page.flowId() != null && (page.flowId().isBlank() || page.flowId().length() > 128)) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "page.flowId 长度需在 1 至 128 之间");
        }
        if (page.stageId() != null && (page.stageId().isBlank() || page.stageId().length() > 128)) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "page.stageId 长度需在 1 至 128 之间");
        }
        if (page.dateField() != null && !"CREATED_AT".equals(page.dateField())
                && !"DUE_AT".equals(page.dateField()) && !"CLOSED_AT".equals(page.dateField())) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "page.dateField 仅支持 CREATED_AT/DUE_AT/CLOSED_AT");
        }
        if (page.period() != null && !"CURRENT_MONTH".equals(page.period())
                && !"CURRENT_QUARTER".equals(page.period()) && !"ALL".equals(page.period())) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "page.period 仅支持 CURRENT_MONTH/CURRENT_QUARTER/ALL");
        }
        if (page.selectedTicketIds() != null) {
            if (page.selectedTicketIds().size() > 50) {
                throw V2ApiException.badRequest("INVALID_REQUEST", "page.selectedTicketIds 最多 50 项");
            }
            for (String tid : page.selectedTicketIds()) {
                if (tid == null || tid.isBlank() || tid.length() > 64) {
                    throw V2ApiException.badRequest("INVALID_REQUEST", "page.selectedTicketIds 存在无效单号");
                }
            }
        }
    }

    private void ensureV2SchemaReady() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.turn')", String.class);
        if (reg == null) {
            throw V2ApiException.unavailable("SCHEMA_NOT_READY", "V2 数据库表尚未初始化", false);
        }
    }

    private record SessionState(int version, UUID activeTurnId) {}
    private record ExistingTurn(UUID turnId, UUID sessionId, String bodyHash) {}
    private record TurnRow(UUID id, UUID sessionId, String state, String resultText, String errorCode, String errorMessage) {}
    private record ReceiptRow(String bodyHash, int responseStatus, String resultText) {}
}
