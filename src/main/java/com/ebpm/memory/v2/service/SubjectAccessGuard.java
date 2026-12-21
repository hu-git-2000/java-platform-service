package com.ebpm.memory.v2.service;

import com.ebpm.memory.v2.engine.CapabilityKinds;
import com.ebpm.memory.v2.model.V2Dtos.PendingStateV2;
import com.ebpm.memory.v2.model.V2Dtos.ProofDto;
import com.ebpm.memory.v2.model.V2Dtos.ResultDto;
import com.ebpm.memory.v2.model.V2Dtos.WorkingStateV2;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 主体权限与证据有效性统一门禁（C09 统一治理）：
 * 被 TurnCoordinator（轮次查询）、V2SessionController（历史回放）与 TurnWorker（下轮模型输入）共同复用，
 * 确保撤权、部门移除、权限版本递增或证据到期后，历史/焦点/回放/模型输入同步屏蔽受影响工单明细。
 */
@Service
public class SubjectAccessGuard {

    public static final String REDACTED_MESSAGE_PLACEHOLDER = "[账号权限或证据时效已变更，该业务查询明细已隐藏，请重新发起查询核实]";
    public static final String CAPABILITY_REDACTED_PLACEHOLDER = "[当前账户已关闭该类资料的读取能力，该回答内容已隐藏]";

    private static final ObjectMapper RESULT_MAPPER = new ObjectMapper();

    /**
     * 历史结果在当前能力下是否仍可读：逐条证明按字段复核来源读取能力；
     * 展示了工单明细的结果需要 tickets.list，仅有统计的结果需要任一工单查询能力。
     */
    public static boolean isResultReadable(ResultDto result, Collection<String> caps) {
        if (result == null) {
            return true;
        }
        Collection<String> safeCaps = caps == null ? List.of() : caps;
        if (result.proofs() != null) {
            for (ProofDto proof : result.proofs()) {
                String cap = CapabilityKinds.forProof(proof.sourceKind(), proof.field());
                if (cap != null && !safeCaps.contains(cap)) {
                    return false;
                }
            }
        }
        if ("TICKETS".equals(result.kind()) && result.evidence() != null) {
            if (result.evidence().returned() > 0) {
                return safeCaps.contains(CapabilityKinds.TICKETS_LIST);
            }
            return safeCaps.contains(CapabilityKinds.TICKETS_LIST) || safeCaps.contains(CapabilityKinds.TICKETS_COUNT);
        }
        return true;
    }

    public record PrincipalState(
            String tenantId,
            String userId,
            String displayName,
            List<String> allowedDepts,
            String zoneId,
            long permissionVersion,
            long memoryEpoch
    ) {
        public boolean hasDeptAccess() {
            return allowedDepts != null && !allowedDepts.isEmpty();
        }
    }

    public record EvidenceRecord(
            boolean valid,
            String rowsCipher
    ) {}

    private final JdbcTemplate jdbcTemplate;

    public SubjectAccessGuard(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public PrincipalState loadPrincipalState(String tenantId, String userId) {
        List<PrincipalState> rows = jdbcTemplate.query(
                """
                SELECT tenant_id, user_id, display_name, allowed_depts, zone_id, permission_version, memory_epoch
                FROM memory_v2.subject_principal
                WHERE tenant_id = ? AND user_id = ?
                """,
                (rs, rowNum) -> {
                    String rawDepts = rs.getString("allowed_depts");
                    List<String> depts = rawDepts == null ? List.of()
                            : Arrays.stream(rawDepts.split(","))
                                    .map(String::trim)
                                    .filter(s -> !s.isEmpty())
                                    .toList();
                    return new PrincipalState(
                            rs.getString("tenant_id"),
                            rs.getString("user_id"),
                            rs.getString("display_name"),
                            depts,
                            rs.getString("zone_id"),
                            rs.getLong("permission_version"),
                            rs.getLong("memory_epoch")
                    );
                },
                tenantId, userId
        );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public EvidenceRecord loadAuthorizedEvidence(String tenantId, String userId, UUID queryRef) {
        if (queryRef == null) {
            return new EvidenceRecord(false, null);
        }
        PrincipalState principal = loadPrincipalState(tenantId, userId);
        if (principal == null || !principal.hasDeptAccess()) {
            return new EvidenceRecord(false, null);
        }
        List<EvidenceRow> rows = jdbcTemplate.query(
                """
                SELECT query_ref, scope_version, expires_at, rows_cipher
                FROM memory_v2.evidence
                WHERE tenant_id = ? AND user_id = ? AND query_ref = ?
                """,
                (rs, rowNum) -> new EvidenceRow(
                        rs.getObject("query_ref", UUID.class),
                        rs.getLong("scope_version"),
                        rs.getTimestamp("expires_at"),
                        rs.getString("rows_cipher")
                ),
                tenantId, userId, queryRef
        );
        if (rows.isEmpty()) {
            return new EvidenceRecord(false, null);
        }
        EvidenceRow ev = rows.getFirst();
        if (!isRowValid(principal, ev)) {
            return new EvidenceRecord(false, null);
        }
        return new EvidenceRecord(true, ev.rowsCipher());
    }

    /**
     * 返回在当前能力下已不可读的历史轮次（依据轮次结果中的证明与工单证据），
     * 供会话回放与下一轮模型历史统一屏蔽对应的助手回答。
     */
    public Set<UUID> findCapabilityRestrictedTurns(String tenantId, String userId, Collection<UUID> turnIds, Collection<String> caps) {
        Set<UUID> restricted = new HashSet<>();
        if (turnIds == null || turnIds.isEmpty()) {
            return restricted;
        }
        List<UUID> distinct = turnIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return restricted;
        }
        String placeholders = String.join(",", Collections.nCopies(distinct.size(), "?"));
        Object[] params = new Object[2 + distinct.size()];
        params[0] = tenantId;
        params[1] = userId;
        for (int i = 0; i < distinct.size(); i++) {
            params[2 + i] = distinct.get(i);
        }
        jdbcTemplate.query(
                "SELECT id, result_json::text AS result_text FROM memory_v2.turn WHERE tenant_id = ? AND user_id = ? AND state = 'COMPLETED' AND id IN ("
                        + placeholders + ")",
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    String text = rs.getString("result_text");
                    if (text == null || text.isBlank()) {
                        return;
                    }
                    try {
                        ResultDto result = RESULT_MAPPER.readValue(text, ResultDto.class);
                        if (!isResultReadable(result, caps)) {
                            restricted.add(id);
                        }
                    } catch (Exception ex) {
                        // 结果无法解析时按不可核验处理，宁可屏蔽也不放行
                        restricted.add(id);
                    }
                },
                params
        );
        return restricted;
    }

    public Map<UUID, Boolean> checkEvidenceValidity(String tenantId, String userId, Collection<UUID> queryRefs) {
        if (queryRefs == null || queryRefs.isEmpty()) {
            return Map.of();
        }
        PrincipalState principal = loadPrincipalState(tenantId, userId);
        List<UUID> distinctRefs = queryRefs.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctRefs.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Boolean> validity = new HashMap<>();
        if (principal == null || !principal.hasDeptAccess()) {
            distinctRefs.forEach(id -> validity.put(id, false));
            return validity;
        }
        String placeholders = String.join(",", Collections.nCopies(distinctRefs.size(), "?"));
        Object[] params = new Object[2 + distinctRefs.size()];
        params[0] = tenantId;
        params[1] = userId;
        for (int i = 0; i < distinctRefs.size(); i++) {
            params[2 + i] = distinctRefs.get(i);
            validity.put(distinctRefs.get(i), false);
        }
        List<EvidenceRow> rows = jdbcTemplate.query(
                "SELECT query_ref, scope_version, expires_at FROM memory_v2.evidence WHERE tenant_id = ? AND user_id = ? AND query_ref IN ("
                        + placeholders + ")",
                (rs, rowNum) -> new EvidenceRow(
                        rs.getObject("query_ref", UUID.class),
                        rs.getLong("scope_version"),
                        rs.getTimestamp("expires_at"),
                        null
                ),
                params
        );
        for (EvidenceRow ev : rows) {
            validity.put(ev.queryRef(), isRowValid(principal, ev));
        }
        return validity;
    }

    public WorkingStateV2 sanitizeWorkingState(String tenantId, String userId, WorkingStateV2 ws) {
        return sanitizeWorkingState(tenantId, userId, ws, List.of());
    }

    public WorkingStateV2 sanitizeWorkingState(String tenantId, String userId, WorkingStateV2 ws, Collection<String> currentCaps) {
        if (ws == null) {
            return WorkingStateV2.empty();
        }
        PrincipalState principal = loadPrincipalState(tenantId, userId);
        boolean validBase = true;
        if (principal == null || !principal.hasDeptAccess()) {
            validBase = false;
        } else if (ws.lastQueryRef() != null) {
            Map<UUID, Boolean> validMap = checkEvidenceValidity(tenantId, userId, List.of(ws.lastQueryRef()));
            if (!Boolean.TRUE.equals(validMap.get(ws.lastQueryRef()))) {
                validBase = false;
            }
        } else if (!ws.focusTicketIds().isEmpty()) {
            // 有历史焦点工单但无关联可校验 queryRef 时，禁止保留未溯源焦点
            validBase = false;
        }
        return applyCapabilityFilter(ws, validBase, currentCaps);
    }

    /**
     * 按当前能力与基础权限/证据有效性裁剪工作状态（只过滤读取和执行副本，不修改原始历史）：
     * - 有 tickets.list 且基础有效：保留经核验的焦点及其筛选条件；
     * - 仅保留 tickets.count 且基础有效：隐藏工单编号、候选编号及 DISPLAYED_IDS 范围，仅保留汇总筛选条件；
     * - 两项均关闭或基础校验失败：清空工单焦点、筛选、旧范围、总数、查询引用、时点、规则版本及依赖待澄清项。
     */
    public static WorkingStateV2 applyCapabilityFilter(WorkingStateV2 ws, boolean validBase, Collection<String> currentCaps) {
        if (ws == null) {
            return WorkingStateV2.empty();
        }
        Collection<String> safeCaps = currentCaps == null ? List.of() : currentCaps;
        boolean hasList = safeCaps.contains(CapabilityKinds.TICKETS_LIST);
        boolean hasCount = safeCaps.contains(CapabilityKinds.TICKETS_COUNT);

        if (validBase && hasList) {
            return ws;
        }
        if (validBase && hasCount) {
            Map<String, Object> safeFilters = new java.util.LinkedHashMap<>();
            if (ws.activeFilters() != null) {
                ws.activeFilters().forEach((k, v) -> {
                    if (!"selectedTicketIds".equals(k)) {
                        safeFilters.put(k, v);
                    }
                });
            }
            boolean displayedScope = "DISPLAYED_IDS".equals(ws.lastScope());
            PendingStateV2 cleanedPending = stripPendingTickets(ws.pending(), false);
            return new WorkingStateV2(
                    List.of(),
                    Collections.unmodifiableMap(safeFilters),
                    displayedScope ? null : ws.lastScope(),
                    displayedScope ? null : ws.lastTotal(),
                    displayedScope ? null : ws.lastQueryRef(),
                    displayedScope ? null : ws.lastAsOf(),
                    displayedScope ? null : ws.lastRuleVersion(),
                    cleanedPending
            );
        }
        PendingStateV2 cleanedPending = stripPendingTickets(ws.pending(), true);
        return new WorkingStateV2(
                List.of(),
                Map.of(),
                null,
                null,
                null,
                null,
                null,
                cleanedPending
        );
    }

    private static PendingStateV2 stripPendingTickets(PendingStateV2 pending, boolean clearTicketQueries) {
        if (pending == null) {
            return null;
        }
        String missing = pending.missing();
        if ("OBJECT".equals(missing) || "SCOPE".equals(missing)) {
            return null;
        }
        if (clearTicketQueries && ("DATE".equals(missing) || "METRIC".equals(missing) || "STATUS".equals(missing) || "LIMIT".equals(missing))) {
            return null;
        }
        return new PendingStateV2(
                pending.missing(),
                pending.question(),
                clearTicketQueries ? null : pending.flowId(),
                clearTicketQueries ? null : pending.stageId(),
                clearTicketQueries ? null : pending.dateField(),
                clearTicketQueries ? null : pending.period(),
                clearTicketQueries ? null : pending.status(),
                clearTicketQueries ? null : pending.metric(),
                clearTicketQueries ? null : pending.explicitLimit(),
                List.of(),
                pending.clarifyCount(),
                pending.expiresAt()
        );
    }

    private static boolean isRowValid(PrincipalState principal, EvidenceRow ev) {
        if (ev.scopeVersion() != principal.permissionVersion()) {
            return false;
        }
        if (ev.expiresAt() == null) {
            return false;
        }
        return ev.expiresAt().toInstant().isAfter(OffsetDateTime.now(ZoneOffset.UTC).toInstant());
    }

    private record EvidenceRow(UUID queryRef, long scopeVersion, Timestamp expiresAt, String rowsCipher) {}
}
