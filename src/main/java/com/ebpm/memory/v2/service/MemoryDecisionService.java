package com.ebpm.memory.v2.service;

import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.gateway.TicketGateway;
import com.ebpm.memory.v2.model.V2Dtos.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * M2 事务 C（长期记忆确认/拒绝、版本演进、软删除与工作台只读查询）：
 * 严格遵循“只有用户显式确认才写入正式记忆版本、并发乐观锁、幂等去重与删除立即不可读”。
 */
@Service
public class MemoryDecisionService {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;
    private final TicketGateway ticketGateway;

    public MemoryDecisionService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper) {
        this(jdbcTemplate, transactionTemplate, cipherService, objectMapper, null);
    }

    @Autowired
    public MemoryDecisionService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper,
            TicketGateway ticketGateway) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
        this.ticketGateway = ticketGateway;
    }

    public ProposalDecisionReceiptDto decideProposal(
            UserContext actor, UUID proposalId, String idempotencyKey, ProposalDecisionRequestDto req) {
        TurnCoordinator.validateIdempotencyKey(idempotencyKey);
        if (req == null || req.decision() == null
                || (!"CONFIRM".equals(req.decision()) && !"REJECT".equals(req.decision()))
                || req.expectedMemoryVersion() == null || req.expectedMemoryVersion() < 0) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "decision 必须为 CONFIRM 或 REJECT，且 expectedMemoryVersion >= 0");
        }
        ensureMemoryTablesReady();

        String key = idempotencyKey.trim();
        String bodyHash = cipherService.digestBody(
                "PROPOSAL_DECISION:" + proposalId + ":" + req.decision() + ":" + req.expectedMemoryVersion()
        );

        return transactionTemplate.execute(status -> {
            int inserted = jdbcTemplate.update(
                    """
                    INSERT INTO memory_v2.request_receipt (
                        id, tenant_id, user_id, operation, request_key, body_hash, response_status, result_json, expires_at
                    ) VALUES (?, ?, ?, 'PROPOSAL_DECISION', ?, ?, 0, '{}'::jsonb, ?)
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
                        WHERE tenant_id = ? AND user_id = ? AND operation = 'PROPOSAL_DECISION' AND request_key = ?
                        FOR UPDATE
                        """,
                        (rs, rowNum) -> new ReceiptRow(
                                rs.getString("body_hash"),
                                rs.getInt("response_status"),
                                rs.getString("result_text")
                        ),
                        actor.tenantId(), actor.userId(), key
                ).stream().findFirst().orElseThrow(() ->
                        V2ApiException.conflict("KEY_REUSED", "提案确认幂等回执冲突，请使用新的 Idempotency-Key"));
                if (!bodyHash.equals(r.bodyHash())) {
                    throw V2ApiException.conflict("KEY_REUSED", "同一 Idempotency-Key 不能用于不同的提案确认请求");
                }
                if (r.responseStatus() != 200) {
                    throw V2ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "相同提案处理请求正在进行中，请稍后重试");
                }
                return objectMapper.readValue(r.resultText(), ProposalDecisionReceiptDto.class);
            }

            List<ProposalRow> proposals = jdbcTemplate.query(
                    """
                    SELECT id, operation, memory_type, key, normalized_key, scope, scope_kind, scope_id,
                           old_value, new_value, target_flow_id, target_stage_id, source_message_id,
                           expected_memory_version, expires_at, state
                    FROM memory_v2.proposal
                    WHERE id = ? AND tenant_id = ? AND user_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new ProposalRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("operation"),
                            rs.getString("memory_type"),
                            rs.getString("key"),
                            rs.getString("normalized_key"),
                            rs.getString("scope"),
                            rs.getString("scope_kind"),
                            rs.getString("scope_id"),
                            cipherService.decryptIfEncrypted(rs.getString("old_value")),
                            cipherService.decryptIfEncrypted(rs.getString("new_value")),
                            rs.getString("target_flow_id"),
                            rs.getString("target_stage_id"),
                            rs.getObject("source_message_id", UUID.class),
                            rs.getInt("expected_memory_version"),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getString("state")
                    ),
                    proposalId, actor.tenantId(), actor.userId()
            );
            if (proposals.isEmpty()) {
                throw V2ApiException.notFound("记忆提案不存在或无权访问");
            }
            ProposalRow prop = proposals.getFirst();
            if ("EXPIRED".equals(prop.state()) || Instant.now().isAfter(prop.expiresAt())) {
                throw V2ApiException.conflict("PROPOSAL_EXPIRED", "该记忆提案已过期，请重新发起确认");
            }
            if (!"PENDING".equals(prop.state())) {
                throw V2ApiException.conflict("PROPOSAL_ALREADY_DECIDED", "该记忆提案已处理（状态：" + prop.state() + "）");
            }

            ProposalDecisionReceiptDto receipt;
            if ("REJECT".equals(req.decision())) {
                jdbcTemplate.update(
                        "UPDATE memory_v2.proposal SET state = 'REJECTED', decided_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ? AND user_id = ?",
                        proposalId, actor.tenantId(), actor.userId()
                );
                insertAuditEvent(actor, "PROPOSAL_REJECTED", "PROPOSAL:" + proposalId,
                        prop.expectedMemoryVersion(), prop.expectedMemoryVersion(), proposalId);
                receipt = new ProposalDecisionReceiptDto(proposalId, "REJECTED", null, null);
            } else {
                // CONFIRM：确认前复核主体、来源消息与目标流程仍有效（事务 C 有效性门禁）
                Integer principalCnt = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM memory_v2.subject_principal WHERE tenant_id = ? AND user_id = ?",
                        Integer.class, actor.tenantId(), actor.userId()
                );
                if (principalCnt == null || principalCnt == 0) {
                    throw V2ApiException.conflict("SUBJECT_INVALID", "当前主体身份已失效，无法确认长期记忆");
                }
                if (prop.sourceMessageId() != null) {
                    List<SourceMsgStatus> srcMsgs = jdbcTemplate.query(
                            "SELECT deleted_at, excluded_from_archive FROM memory_v2.message WHERE tenant_id = ? AND user_id = ? AND id = ?",
                            (rs, rowNum) -> new SourceMsgStatus(rs.getTimestamp("deleted_at") != null, rs.getBoolean("excluded_from_archive")),
                            actor.tenantId(), actor.userId(), prop.sourceMessageId()
                    );
                    if (srcMsgs.isEmpty() || srcMsgs.getFirst().deleted() || srcMsgs.getFirst().excluded()) {
                        throw V2ApiException.conflict("SOURCE_INVALIDATED", "提案对应的原始对话消息已删除或不可留存，无法确认生效");
                    }
                }
                if ("ALIAS".equals(prop.memoryType()) && !"REVOKE".equals(prop.operation()) && ticketGateway != null) {
                    var flows = prop.targetFlowId() == null ? List.<TicketGateway.FlowCatalogEntry>of()
                            : ticketGateway.findFlows(actor.tenantId(), prop.targetFlowId(), null);
                    boolean validTarget = flows.stream().anyMatch(f -> f.flowId().equals(prop.targetFlowId())
                            && (prop.targetStageId() == null || prop.targetStageId().isBlank() || f.stages().contains(prop.targetStageId())));
                    if (!validTarget) {
                        throw V2ApiException.conflict("TARGET_FLOW_INVALID", "别名指向的目标流程或环节已失效，无法确认生效");
                    }
                }

                // 先锁或建记忆槽位，再做乐观版本校验与版本演进
                jdbcTemplate.update(
                        """
                        INSERT INTO memory_v2.memory_item (
                            id, tenant_id, user_id, type, scope_kind, scope_id, normalized_key, display_key, active_version, state
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 'ACTIVE')
                        ON CONFLICT (tenant_id, user_id, type, scope_kind, scope_id, normalized_key) DO NOTHING
                        """,
                        UUID.randomUUID(), actor.tenantId(), actor.userId(),
                        prop.memoryType(), prop.scopeKind(), prop.scopeId(), prop.normalizedKey(), prop.key()
                );
                MemoryItemLock item = jdbcTemplate.query(
                        """
                        SELECT id, active_version, state
                        FROM memory_v2.memory_item
                        WHERE tenant_id = ? AND user_id = ? AND type = ? AND scope_kind = ? AND scope_id = ? AND normalized_key = ?
                        FOR UPDATE
                        """,
                        (rs, rowNum) -> new MemoryItemLock(
                                rs.getObject("id", UUID.class),
                                rs.getInt("active_version"),
                                rs.getString("state")
                        ),
                        actor.tenantId(), actor.userId(),
                        prop.memoryType(), prop.scopeKind(), prop.scopeId(), prop.normalizedKey()
                ).getFirst();

                if (item.activeVersion() != req.expectedMemoryVersion()
                        || item.activeVersion() != prop.expectedMemoryVersion()) {
                    throw V2ApiException.conflict("MEMORY_VERSION_CONFLICT",
                            "记忆槽位版本已变化（当前版本 v" + item.activeVersion() + "），请刷新后重新确认");
                }

                int newVersion = item.activeVersion() + 1;
                if ("REVOKE".equals(prop.operation())) {
                    if (item.activeVersion() <= 0 || !"ACTIVE".equals(item.state())) {
                        throw V2ApiException.conflict("MEMORY_NOT_ACTIVE", "该记忆当前未处于生效状态，无法撤销");
                    }
                    jdbcTemplate.update(
                            "UPDATE memory_v2.memory_item SET active_version = ?, state = 'REVOKED', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ? AND user_id = ?",
                            newVersion, item.id(), actor.tenantId(), actor.userId()
                    );
                    jdbcTemplate.update(
                            """
                            INSERT INTO memory_v2.memory_version (
                                id, item_id, tenant_id, user_id, version, typed_value, target_flow_id, target_stage_id,
                                source_message_id, origin, changed_by
                            ) VALUES (?, ?, ?, ?, ?, '', NULL, NULL, ?, 'USER_REVOKE', ?)
                            """,
                            UUID.randomUUID(), item.id(), actor.tenantId(), actor.userId(), newVersion,
                            prop.sourceMessageId(), actor.userId()
                    );
                } else {
                    if (prop.newValue() == null || prop.newValue().isBlank()) {
                        throw V2ApiException.badRequest("INVALID_REQUEST", "提案缺少目标值，无法确认保存");
                    }
                    jdbcTemplate.update(
                            "UPDATE memory_v2.memory_item SET active_version = ?, display_key = ?, state = 'ACTIVE', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ? AND user_id = ?",
                            newVersion, prop.key(), item.id(), actor.tenantId(), actor.userId()
                    );
                    jdbcTemplate.update(
                            """
                            INSERT INTO memory_v2.memory_version (
                                id, item_id, tenant_id, user_id, version, typed_value, target_flow_id, target_stage_id,
                                source_message_id, origin, changed_by
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'USER_CONFIRM', ?)
                            """,
                            UUID.randomUUID(), item.id(), actor.tenantId(), actor.userId(), newVersion,
                            cipherService.encryptNullable(prop.newValue()), prop.targetFlowId(), prop.targetStageId(),
                            prop.sourceMessageId(), actor.userId()
                    );
                }

                jdbcTemplate.update(
                        "UPDATE memory_v2.proposal SET state = 'CONFIRMED', decided_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ? AND user_id = ?",
                        proposalId, actor.tenantId(), actor.userId()
                );
                jdbcTemplate.update(
                        "UPDATE memory_v2.subject_principal SET memory_epoch = memory_epoch + 1, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ?",
                        actor.tenantId(), actor.userId()
                );
                jdbcTemplate.update(
                        """
                        INSERT INTO memory_v2.source_link (
                            id, tenant_id, user_id, parent_kind, parent_id, parent_version, derived_kind, derived_id
                        ) VALUES (?, ?, ?, 'PROPOSAL', ?, 1, 'MEMORY_VERSION', ?)
                        """,
                        UUID.randomUUID(), actor.tenantId(), actor.userId(),
                        proposalId.toString(), item.id() + ":v" + newVersion
                );
                insertAuditEvent(actor,
                        "REVOKE".equals(prop.operation()) ? "MEMORY_REVOKED" : "MEMORY_CONFIRMED",
                        "MEMORY:" + item.id(), item.activeVersion(), newVersion, proposalId);
                receipt = new ProposalDecisionReceiptDto(proposalId, "CONFIRMED", item.id(), newVersion);
            }

            jdbcTemplate.update(
                    """
                    UPDATE memory_v2.request_receipt
                    SET response_status = 200, result_json = CAST(? AS jsonb)
                    WHERE tenant_id = ? AND user_id = ? AND operation = 'PROPOSAL_DECISION' AND request_key = ?
                    """,
                    objectMapper.writeValueAsString(receipt),
                    actor.tenantId(), actor.userId(), key
            );
            return receipt;
        });
    }

    public MemoryDeleteReceiptDto deleteMemory(UserContext actor, UUID memoryId, Integer expectedVersion) {
        ensureMemoryTablesReady();
        return transactionTemplate.execute(status -> {
            List<MemoryItemDeleteRow> items = jdbcTemplate.query(
                    """
                    SELECT id, type, scope_kind, scope_id, normalized_key, display_key, active_version, state
                    FROM memory_v2.memory_item
                    WHERE id = ? AND tenant_id = ? AND user_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new MemoryItemDeleteRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("type"),
                            rs.getString("scope_kind"),
                            rs.getString("scope_id"),
                            rs.getString("normalized_key"),
                            rs.getString("display_key"),
                            rs.getInt("active_version"),
                            rs.getString("state")
                    ),
                    memoryId, actor.tenantId(), actor.userId()
            );
            if (items.isEmpty()) {
                throw V2ApiException.notFound("长期记忆不存在或无权访问");
            }
            MemoryItemDeleteRow item = items.getFirst();
            if (expectedVersion != null && item.activeVersion() != expectedVersion) {
                throw V2ApiException.conflict("MEMORY_VERSION_CONFLICT",
                        "记忆版本已变化（当前版本 v" + item.activeVersion() + "），请刷新后重试删除");
            }

            if (!"DELETED".equals(item.state())) {
                List<String> oldValues = jdbcTemplate.query(
                        "SELECT typed_value FROM memory_v2.memory_version WHERE tenant_id = ? AND user_id = ? AND item_id = ? AND typed_value <> ''",
                        (rs, rowNum) -> cipherService.decryptIfEncrypted(rs.getString(1)),
                        actor.tenantId(), actor.userId(), memoryId
                );

                // 1. 标记 DELETED，使同槽位待确认提案失效，并清理历史版本与提案正文（M07）
                jdbcTemplate.update(
                        "UPDATE memory_v2.memory_item SET state = 'DELETED', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ? AND user_id = ?",
                        memoryId, actor.tenantId(), actor.userId()
                );
                jdbcTemplate.update(
                        """
                        UPDATE memory_v2.memory_version
                        SET typed_value = '', target_flow_id = NULL, target_stage_id = NULL
                        WHERE tenant_id = ? AND user_id = ? AND item_id = ?
                        """,
                        actor.tenantId(), actor.userId(), memoryId
                );
                jdbcTemplate.update(
                        """
                        UPDATE memory_v2.proposal
                        SET state = CASE WHEN state = 'PENDING' THEN 'SUPERSEDED' ELSE state END,
                            decided_at = CASE WHEN state = 'PENDING' THEN CURRENT_TIMESTAMP ELSE decided_at END,
                            old_value = NULL, new_value = NULL, source_excerpt = '[已删除]'
                        WHERE tenant_id = ? AND user_id = ? AND memory_type = ? AND scope_kind = ? AND scope_id = ?
                          AND normalized_key = ?
                        """,
                        actor.tenantId(), actor.userId(),
                        item.type(), item.scopeKind(), item.scopeId(), item.normalizedKey()
                );

                // 2. 立即阻断受影响的派生归档摘要（来源会话归档及含被删词条的活跃归档）
                invalidateDerivedArchives(actor, memoryId, item.displayKey(), oldValues);

                jdbcTemplate.update(
                        "UPDATE memory_v2.subject_principal SET memory_epoch = memory_epoch + 1, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ?",
                        actor.tenantId(), actor.userId()
                );
                insertAuditEvent(actor, "MEMORY_DELETED", "MEMORY:" + memoryId,
                        item.activeVersion(), item.activeVersion(), null);
            }

            Long epoch = jdbcTemplate.queryForObject(
                    "SELECT memory_epoch FROM memory_v2.subject_principal WHERE tenant_id = ? AND user_id = ?",
                    Long.class, actor.tenantId(), actor.userId()
            );
            return new MemoryDeleteReceiptDto(
                    memoryId, true, item.activeVersion(), epoch != null ? epoch : 1L, Instant.now().toString()
            );
        });
    }

    public MemoryWorkbenchDto listWorkbench(UserContext actor) {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.memory_item')", String.class);
        if (reg == null) {
            return new MemoryWorkbenchDto(1L, List.of(), List.of(), List.of());
        }
        List<Long> epochs = jdbcTemplate.query(
                "SELECT memory_epoch FROM memory_v2.subject_principal WHERE tenant_id = ? AND user_id = ?",
                (rs, rowNum) -> rs.getLong(1),
                actor.tenantId(), actor.userId()
        );
        long epoch = epochs.isEmpty() ? 1L : epochs.getFirst();

        List<MemoryItemViewDto> memories = jdbcTemplate.query(
                """
                SELECT i.id, i.type, i.scope_kind, i.scope_id, i.display_key,
                       COALESCE(v.typed_value, '') AS typed_value,
                       v.target_flow_id, v.target_stage_id, i.active_version, i.state, i.updated_at
                FROM memory_v2.memory_item i
                LEFT JOIN memory_v2.memory_version v
                  ON v.tenant_id = i.tenant_id AND v.user_id = i.user_id
                 AND v.item_id = i.id AND v.version = i.active_version
                WHERE i.tenant_id = ? AND i.user_id = ? AND i.state IN ('ACTIVE', 'REVOKED')
                ORDER BY i.updated_at DESC
                LIMIT 100
                """,
                (rs, rowNum) -> new MemoryItemViewDto(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getString("scope_kind"),
                        rs.getString("scope_id"),
                        rs.getString("display_key"),
                        cipherService.decryptIfEncrypted(rs.getString("typed_value")),
                        rs.getString("target_flow_id"),
                        rs.getString("target_stage_id"),
                        rs.getInt("active_version"),
                        rs.getString("state"),
                        rs.getTimestamp("updated_at").toInstant().toString()
                ),
                actor.tenantId(), actor.userId()
        );

        List<PendingProposalViewDto> pending = jdbcTemplate.query(
                """
                SELECT id, operation, memory_type, key, scope, old_value, new_value,
                       target_flow_id, target_stage_id, source_excerpt, expected_memory_version,
                       expires_at, created_at
                FROM memory_v2.proposal
                WHERE tenant_id = ? AND user_id = ? AND state = 'PENDING' AND expires_at > CURRENT_TIMESTAMP
                ORDER BY created_at DESC
                LIMIT 30
                """,
                (rs, rowNum) -> new PendingProposalViewDto(
                        rs.getObject("id", UUID.class),
                        rs.getString("operation"),
                        rs.getString("memory_type"),
                        rs.getString("key"),
                        rs.getString("scope"),
                        cipherService.decryptIfEncrypted(rs.getString("old_value")),
                        cipherService.decryptIfEncrypted(rs.getString("new_value")),
                        rs.getString("target_flow_id"),
                        rs.getString("target_stage_id"),
                        cipherService.decryptIfEncrypted(rs.getString("source_excerpt")),
                        rs.getInt("expected_memory_version"),
                        rs.getTimestamp("expires_at").toInstant().toString(),
                        rs.getTimestamp("created_at").toInstant().toString()
                ),
                actor.tenantId(), actor.userId()
        );

        List<AuditEventViewDto> audits = jdbcTemplate.query(
                """
                SELECT id, event, entity_ref, old_version, new_version, occurred_at
                FROM memory_v2.audit_event
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY occurred_at DESC
                LIMIT 20
                """,
                (rs, rowNum) -> new AuditEventViewDto(
                        rs.getObject("id", UUID.class),
                        rs.getString("event"),
                        rs.getString("entity_ref"),
                        (Integer) rs.getObject("old_version"),
                        (Integer) rs.getObject("new_version"),
                        rs.getTimestamp("occurred_at").toInstant().toString()
                ),
                actor.tenantId(), actor.userId()
        );

        return new MemoryWorkbenchDto(epoch, memories, pending, audits);
    }

    private void invalidateDerivedArchives(UserContext actor, UUID memoryId, String displayKey, List<String> oldValues) {
        // 2a. 按来源消息阻断来源会话的归档摘要
        jdbcTemplate.update(
                """
                UPDATE memory_v2.summary sm
                SET status = 'INVALIDATED'
                WHERE sm.tenant_id = ? AND sm.user_id = ? AND sm.kind = 'ARCHIVE' AND sm.status = 'ACTIVE'
                  AND sm.session_id IN (
                      SELECT DISTINCT m.session_id
                      FROM memory_v2.memory_version mv
                      JOIN memory_v2.message m
                        ON m.tenant_id = mv.tenant_id AND m.user_id = mv.user_id AND m.id = mv.source_message_id
                      WHERE mv.tenant_id = ? AND mv.user_id = ? AND mv.item_id = ? AND mv.source_message_id IS NOT NULL
                  )
                """,
                actor.tenantId(), actor.userId(), actor.tenantId(), actor.userId(), memoryId
        );

        // 2b. 对仍活跃的跨会话归档正文检查是否包含被删除的关键词/别名，命中即阻断（M07）
        List<String> terms = new java.util.ArrayList<>();
        if (displayKey != null && !displayKey.isBlank()) {
            terms.add(com.ebpm.memory.v2.engine.MemoryKeyNormalizer.normalizeKey(displayKey));
        }
        if (oldValues != null) {
            for (String v : oldValues) {
                String nv = com.ebpm.memory.v2.engine.MemoryKeyNormalizer.normalizeKey(v);
                if (!nv.isEmpty() && nv.length() >= 2) {
                    terms.add(nv);
                }
            }
        }
        if (terms.isEmpty()) {
            return;
        }
        List<ActiveArchiveRow> archives = jdbcTemplate.query(
                "SELECT id, body_cipher FROM memory_v2.summary WHERE tenant_id = ? AND user_id = ? AND kind = 'ARCHIVE' AND status = 'ACTIVE'",
                (rs, rowNum) -> new ActiveArchiveRow(rs.getObject("id", UUID.class), rs.getString("body_cipher")),
                actor.tenantId(), actor.userId()
        );
        for (ActiveArchiveRow ar : archives) {
            String plain = com.ebpm.memory.v2.engine.MemoryKeyNormalizer.normalizeKey(cipherService.decrypt(ar.bodyCipher()));
            if (terms.stream().anyMatch(t -> !t.isEmpty() && plain.contains(t))) {
                jdbcTemplate.update(
                        "UPDATE memory_v2.summary SET status = 'INVALIDATED' WHERE id = ? AND tenant_id = ? AND user_id = ?",
                        ar.id(), actor.tenantId(), actor.userId()
                );
            }
        }
    }

    private void insertAuditEvent(
            UserContext actor, String event, String entityRef, Integer oldVersion, Integer newVersion, UUID requestRef) {
        jdbcTemplate.update(
                """
                INSERT INTO memory_v2.audit_event (
                    id, tenant_id, user_id, actor, event, entity_ref, old_version, new_version, request_ref
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), actor.tenantId(), actor.userId(), actor.userId(),
                event, entityRef, oldVersion, newVersion, requestRef
        );
    }

    private void ensureMemoryTablesReady() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.memory_item')", String.class);
        if (reg == null) {
            throw V2ApiException.unavailable("SCHEMA_NOT_READY", "V2 记忆表尚未初始化", false);
        }
    }

    private record ReceiptRow(String bodyHash, int responseStatus, String resultText) {}
    private record ProposalRow(
            UUID id, String operation, String memoryType, String key, String normalizedKey,
            String scope, String scopeKind, String scopeId, String oldValue, String newValue,
            String targetFlowId, String targetStageId, UUID sourceMessageId,
            int expectedMemoryVersion, Instant expiresAt, String state
    ) {}
    private record MemoryItemLock(UUID id, int activeVersion, String state) {}
    private record MemoryItemDeleteRow(
            UUID id, String type, String scopeKind, String scopeId, String normalizedKey, String displayKey,
            int activeVersion, String state
    ) {}
    private record SourceMsgStatus(boolean deleted, boolean excluded) {}
    private record ActiveArchiveRow(UUID id, String bodyCipher) {}
}
