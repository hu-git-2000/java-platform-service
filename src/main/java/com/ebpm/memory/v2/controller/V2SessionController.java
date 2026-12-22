package com.ebpm.memory.v2.controller;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.gateway.TicketGateway;
import com.ebpm.memory.v2.model.V2Dtos.ArchiveReceiptDto;
import com.ebpm.memory.v2.model.V2Dtos.ArchiveRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.ArchiveStatusDto;
import com.ebpm.memory.v2.model.V2Dtos.WorkingStateV2;
import com.ebpm.memory.v2.service.ArchiveService;
import com.ebpm.memory.v2.service.CapabilityRegistry;
import com.ebpm.memory.v2.service.SubjectAccessGuard;
import com.ebpm.memory.v2.service.V2ApiException;
import com.ebpm.memory.v2.service.V2OperationalService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * V2 会话查询与能力元数据只读接口（GET 不再隐式创建会话，跨主体访问统一返回 404，读历史统一复核权限与证据时效）。
 */
@RestController
@RequestMapping("/api/v2")
public class V2SessionController {

    private final JdbcTemplate jdbcTemplate;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;
    private final CapabilityRegistry capabilityRegistry;
    private final TicketGateway ticketGateway;
    private final SubjectAccessGuard subjectAccessGuard;
    private final ArchiveService archiveService;
    private final EbpmProperties properties;
    private final V2OperationalService operationalService;

    public V2SessionController(
            JdbcTemplate jdbcTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper,
            CapabilityRegistry capabilityRegistry,
            TicketGateway ticketGateway,
            SubjectAccessGuard subjectAccessGuard,
            ArchiveService archiveService) {
        this(jdbcTemplate, cipherService, objectMapper, capabilityRegistry, ticketGateway, subjectAccessGuard, archiveService, new EbpmProperties(), null);
    }

    public V2SessionController(
            JdbcTemplate jdbcTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper,
            CapabilityRegistry capabilityRegistry,
            TicketGateway ticketGateway,
            SubjectAccessGuard subjectAccessGuard,
            ArchiveService archiveService,
            EbpmProperties properties) {
        this(jdbcTemplate, cipherService, objectMapper, capabilityRegistry, ticketGateway, subjectAccessGuard, archiveService, properties, null);
    }

    @Autowired
    public V2SessionController(
            JdbcTemplate jdbcTemplate,
            CipherService cipherService,
            ObjectMapper objectMapper,
            CapabilityRegistry capabilityRegistry,
            TicketGateway ticketGateway,
            SubjectAccessGuard subjectAccessGuard,
            ArchiveService archiveService,
            EbpmProperties properties,
            @Autowired(required = false) V2OperationalService operationalService) {
        this.jdbcTemplate = jdbcTemplate;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
        this.capabilityRegistry = capabilityRegistry;
        this.ticketGateway = ticketGateway;
        this.subjectAccessGuard = subjectAccessGuard;
        this.archiveService = archiveService;
        this.properties = properties;
        this.operationalService = operationalService;
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        UserContext actor = UserContextHolder.get();
        List<String> caps = capabilityRegistry.resolveCapabilities(actor, "NORMAL");
        // 按当前能力裁剪流程目录：开启 flow.read 才返回环节与逾期规则；
        // 仅保留工单查询时只返回流程选择器所需的编号与名称；全部关闭时返回空列表
        List<Object> flows = new ArrayList<>();
        boolean canReadFlow = caps.contains("flow.read");
        boolean canQueryTickets = caps.contains("tickets.list") || caps.contains("tickets.count");
        if (canReadFlow || canQueryTickets) {
            for (var f : ticketGateway.findFlows(actor.tenantId(), null, null)) {
                if (canReadFlow) {
                    flows.add(f);
                } else {
                    Map<String, Object> minimal = new java.util.LinkedHashMap<>();
                    minimal.put("flowId", f.flowId());
                    minimal.put("flowName", f.flowName());
                    flows.add(minimal);
                }
            }
        }
        return Map.of(
                "userId", actor.userId(),
                "tenantId", actor.tenantId(),
                "displayName", actor.displayName(),
                "allowedDepts", actor.allowedDepts(),
                "sourceType", ticketGateway.sourceType(),
                "sourceAvailable", ticketGateway.isAvailable(),
                "capabilities", caps,
                "flows", flows
        );
    }

    @GetMapping("/sessions")
    public List<Map<String, Object>> listSessions() {
        UserContext actor = UserContextHolder.get();
        if (!sessionTableExists()) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT id, title, version, last_seq, covered_seq, active_turn_id, archive_state, archive_epoch, updated_at
                FROM memory_v2.session
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY updated_at DESC
                LIMIT 30
                """,
                (rs, rowNum) -> {
                    UUID activeTurn = rs.getObject("active_turn_id", UUID.class);
                    Timestamp ts = rs.getTimestamp("updated_at");
                    return Map.of(
                            "sessionId", rs.getObject("id", UUID.class),
                            "title", cipherService.decryptIfEncrypted(rs.getString("title")),
                            "version", rs.getInt("version"),
                            "lastSeq", rs.getInt("last_seq"),
                            "coveredSeq", rs.getInt("covered_seq"),
                            "activeTurnId", activeTurn != null ? activeTurn.toString() : "",
                            "archiveState", rs.getString("archive_state"),
                            "archiveEpoch", rs.getInt("archive_epoch"),
                            "updatedAt", ts != null ? ts.toInstant().toString() : ""
                    );
                },
                actor.tenantId(), actor.userId()
        );
    }

    @GetMapping("/sessions/{sessionId}")
    public Map<String, Object> getSession(@PathVariable UUID sessionId) {
        UserContext actor = UserContextHolder.get();
        if (!sessionTableExists()) {
            throw V2ApiException.notFound("会话不存在");
        }
        List<String> currentCaps = capabilityRegistry.resolveCapabilities(actor, "NORMAL");
        List<Map<String, Object>> sessions = jdbcTemplate.query(
                """
                SELECT id, title, version, last_seq, covered_seq, active_turn_id, working_state::text AS ws_text,
                       archive_state, archive_epoch
                FROM memory_v2.session
                WHERE tenant_id = ? AND user_id = ? AND id = ?
                """,
                (rs, rowNum) -> {
                    WorkingStateV2 rawWs = objectMapper.readValue(rs.getString("ws_text"), WorkingStateV2.class);
                    WorkingStateV2 safeWs = subjectAccessGuard.sanitizeWorkingState(actor.tenantId(), actor.userId(), rawWs, currentCaps);
                    UUID activeTurn = rs.getObject("active_turn_id", UUID.class);
                    return Map.of(
                            "sessionId", rs.getObject("id", UUID.class),
                            "title", cipherService.decryptIfEncrypted(rs.getString("title")),
                            "version", rs.getInt("version"),
                            "lastSeq", rs.getInt("last_seq"),
                            "coveredSeq", rs.getInt("covered_seq"),
                            "activeTurnId", activeTurn != null ? activeTurn.toString() : "",
                            "workingState", safeWs,
                            "archiveState", rs.getString("archive_state"),
                            "archiveEpoch", rs.getInt("archive_epoch")
                    );
                },
                actor.tenantId(), actor.userId(), sessionId
        );
        if (sessions.isEmpty()) {
            throw V2ApiException.notFound("会话不存在或无权访问");
        }

        List<RawSessionMsg> rawMessages = jdbcTemplate.query(
                """
                SELECT id, seq, turn_id, role, content_cipher, card_ref, mode, created_at
                FROM memory_v2.message
                WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND deleted_at IS NULL
                ORDER BY seq ASC
                """,
                (rs, rowNum) -> new RawSessionMsg(
                        rs.getObject("id", UUID.class),
                        rs.getInt("seq"),
                        rs.getObject("turn_id", UUID.class),
                        rs.getString("role"),
                        rs.getString("content_cipher"),
                        rs.getObject("card_ref", UUID.class),
                        rs.getString("mode"),
                        rs.getTimestamp("created_at")
                ),
                actor.tenantId(), actor.userId(), sessionId
        );

        Map<UUID, Boolean> evValidity = subjectAccessGuard.checkEvidenceValidity(
                actor.tenantId(), actor.userId(),
                rawMessages.stream().map(RawSessionMsg::cardRef).filter(Objects::nonNull).toList()
        );
        Set<UUID> capabilityRestricted = subjectAccessGuard.findCapabilityRestrictedTurns(
                actor.tenantId(), actor.userId(),
                rawMessages.stream().filter(m -> "assistant".equals(m.role())).map(RawSessionMsg::turnId).filter(Objects::nonNull).toList(),
                currentCaps
        );
        List<Map<String, Object>> messages = new ArrayList<>();
        for (RawSessionMsg m : rawMessages) {
            boolean redacted = m.cardRef() != null && !Boolean.TRUE.equals(evValidity.get(m.cardRef()));
            boolean capRedacted = !redacted && "assistant".equals(m.role())
                    && m.turnId() != null && capabilityRestricted.contains(m.turnId());
            String content = redacted
                    ? SubjectAccessGuard.REDACTED_MESSAGE_PLACEHOLDER
                    : (capRedacted ? SubjectAccessGuard.CAPABILITY_REDACTED_PLACEHOLDER : cipherService.decrypt(m.contentCipher()));
            String cardRefOut = (!redacted && !capRedacted && m.cardRef() != null) ? m.cardRef().toString() : "";
            messages.add(Map.of(
                    "id", m.id(),
                    "seq", m.seq(),
                    "turnId", m.turnId(),
                    "role", m.role(),
                    "content", content,
                    "cardRef", cardRefOut,
                    "mode", m.mode(),
                    "createdAt", m.createdAt().toInstant().toString()
            ));
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>(sessions.getFirst());
        result.put("messages", messages);
        return result;
    }

    @PostMapping("/sessions/{sessionId}/archive")
    public ResponseEntity<ArchiveReceiptDto> startArchive(
            @PathVariable UUID sessionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody String rawJson) {
        UserContext actor = UserContextHolder.get();
        boolean writesAccepted = operationalService != null
                ? operationalService.isWritesAccepted(actor == null ? null : actor.tenantId())
                : properties.getV2().isAcceptNewWrites();
        if (!writesAccepted) {
            throw V2ApiException.unavailable("SERVICE_FROZEN", "服务当前处于只读回退状态，已停止接收新写入", true);
        }
        if (operationalService != null && actor != null) {
            operationalService.enforceWriteRateAndQuota(actor.tenantId(), actor.userId(), false);
        }
        ArchiveRequestDto req = V2TurnController.parseStrictJson(rawJson, ArchiveRequestDto.class);
        ArchiveReceiptDto receipt = archiveService.startArchive(actor, sessionId, idempotencyKey, req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(receipt);
    }

    @GetMapping("/sessions/{sessionId}/archive")
    public ArchiveStatusDto getArchive(@PathVariable UUID sessionId) {
        UserContext actor = UserContextHolder.get();
        return archiveService.getArchiveStatus(actor, sessionId);
    }

    private record RawSessionMsg(
            UUID id, int seq, UUID turnId, String role, String contentCipher,
            UUID cardRef, String mode, Timestamp createdAt
    ) {}

    private boolean sessionTableExists() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.session')", String.class);
        return reg != null;
    }
}
