package com.ebpm.memory.v2.engine;

import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.engine.MemoryEngineModels.MemoryRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 分类型个人记忆读取器：严格按租户、用户、生效状态、有效期及版本读取，不修改热度计数。
 */
@Service
public class MemoryReader {

    public static final String PREF_LIMIT_KEY = "ticket.list.limit";

    private final JdbcTemplate jdbcTemplate;
    private final CipherService cipherService;

    public MemoryReader(JdbcTemplate jdbcTemplate, CipherService cipherService) {
        this.jdbcTemplate = jdbcTemplate;
        this.cipherService = cipherService;
    }

    public List<MemoryRecord> loadActivePreferences(String tenantId, String userId, String flowId) {
        if (!tableExists()) {
            return List.of();
        }
        String safeFlow = flowId == null ? "" : flowId.trim();
        String sql = """
                SELECT i.id, i.active_version, i.type, i.scope_kind, i.scope_id,
                       i.normalized_key, i.display_key, i.expires_at,
                       v.typed_value, v.target_flow_id, v.target_stage_id, v.source_message_id
                FROM memory_v2.memory_item i
                JOIN memory_v2.memory_version v
                  ON v.tenant_id = i.tenant_id AND v.user_id = i.user_id
                 AND v.item_id = i.id AND v.version = i.active_version
                WHERE i.tenant_id = ? AND i.user_id = ?
                  AND i.type = 'PREFERENCE' AND i.state = 'ACTIVE'
                  AND (i.expires_at IS NULL OR i.expires_at > CURRENT_TIMESTAMP)
                  AND (i.scope_kind = 'GLOBAL' OR (? <> '' AND i.scope_kind = 'FLOW' AND i.scope_id = ?))
                ORDER BY CASE WHEN i.scope_kind = 'FLOW' THEN 0 ELSE 1 END, i.updated_at DESC
                """;
        return jdbcTemplate.query(sql, this::mapRecord, tenantId, userId, safeFlow, safeFlow);
    }

    public List<MemoryRecord> findMatchingAliasesInText(String tenantId, String userId, String message) {
        if (!tableExists() || message == null || message.isBlank()) {
            return List.of();
        }
        String normMessage = MemoryKeyNormalizer.normalizeKey(message);
        List<MemoryRecord> allActive = loadAllActiveByType(tenantId, userId, "ALIAS");
        List<MemoryRecord> matched = new ArrayList<>();
        for (MemoryRecord rec : allActive) {
            if (!rec.normalizedKey().isEmpty() && normMessage.contains(rec.normalizedKey())) {
                matched.add(rec);
            }
        }
        return matched;
    }

    public List<MemoryRecord> lookupExactByKey(String tenantId, String userId, String type, String rawKey) {
        if (!tableExists()) {
            return List.of();
        }
        String normKey = MemoryKeyNormalizer.normalizeKey(rawKey);
        if (normKey.isEmpty()) {
            return List.of();
        }
        String sql = """
                SELECT i.id, i.active_version, i.type, i.scope_kind, i.scope_id,
                       i.normalized_key, i.display_key, i.expires_at,
                       v.typed_value, v.target_flow_id, v.target_stage_id, v.source_message_id
                FROM memory_v2.memory_item i
                JOIN memory_v2.memory_version v
                  ON v.tenant_id = i.tenant_id AND v.user_id = i.user_id
                 AND v.item_id = i.id AND v.version = i.active_version
                WHERE i.tenant_id = ? AND i.user_id = ?
                  AND i.type = ? AND i.state = 'ACTIVE'
                  AND (i.expires_at IS NULL OR i.expires_at > CURRENT_TIMESTAMP)
                  AND i.normalized_key = ?
                ORDER BY CASE WHEN i.scope_kind = 'FLOW' THEN 0 ELSE 1 END, i.updated_at DESC
                """;
        return jdbcTemplate.query(sql, this::mapRecord, tenantId, userId, type, normKey);
    }

    public List<MemoryRecord> searchExperiences(String tenantId, String userId, List<String> terms) {
        if (!tableExists() || terms == null || terms.isEmpty()) {
            return List.of();
        }
        List<String> nonEmpty = terms.stream()
                .filter(t -> t != null && !t.isBlank())
                .map(t -> t.trim().toLowerCase(java.util.Locale.ROOT))
                .distinct()
                .toList();
        if (nonEmpty.isEmpty()) {
            return List.of();
        }
        String sql = """
                SELECT i.id, i.active_version, i.type, i.scope_kind, i.scope_id,
                       i.normalized_key, i.display_key, i.expires_at,
                       v.typed_value, v.target_flow_id, v.target_stage_id, v.source_message_id
                FROM memory_v2.memory_item i
                JOIN memory_v2.memory_version v
                  ON v.tenant_id = i.tenant_id AND v.user_id = i.user_id
                 AND v.item_id = i.id AND v.version = i.active_version
                WHERE i.tenant_id = ? AND i.user_id = ?
                  AND i.type = 'EXPERIENCE' AND i.state = 'ACTIVE'
                  AND (i.expires_at IS NULL OR i.expires_at > CURRENT_TIMESTAMP)
                ORDER BY i.updated_at DESC
                LIMIT 50
                """;
        List<MemoryRecord> candidates = jdbcTemplate.query(sql, this::mapRecord, tenantId, userId);
        return candidates.stream()
                .filter(rec -> {
                    String keyLower = rec.displayKey() == null ? "" : rec.displayKey().toLowerCase(java.util.Locale.ROOT);
                    String valLower = rec.typedValue() == null ? "" : rec.typedValue().toLowerCase(java.util.Locale.ROOT);
                    return nonEmpty.stream().anyMatch(t -> keyLower.contains(t) || valLower.contains(t));
                })
                .limit(5)
                .toList();
    }

    public record ArchiveSummaryHit(UUID sessionId, String title, int sourceVersion, String summaryText) {}

    public List<ArchiveSummaryHit> searchReadyArchives(String tenantId, String userId, List<String> terms) {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.summary')", String.class);
        if (reg == null || terms == null || terms.isEmpty()) {
            return List.of();
        }
        List<ArchiveSummaryHit> candidates = jdbcTemplate.query(
                """
                SELECT s.id AS session_id, s.title, sm.source_version, sm.body_cipher
                FROM memory_v2.session s
                JOIN memory_v2.summary sm
                  ON sm.tenant_id = s.tenant_id AND sm.user_id = s.user_id
                 AND sm.session_id = s.id AND sm.archive_epoch = s.archive_epoch
                WHERE s.tenant_id = ? AND s.user_id = ?
                  AND s.archive_state = 'READY'
                  AND sm.kind = 'ARCHIVE' AND sm.status = 'ACTIVE'
                ORDER BY s.updated_at DESC
                LIMIT 20
                """,
                (rs, rowNum) -> new ArchiveSummaryHit(
                        rs.getObject("session_id", UUID.class),
                        cipherService.decryptIfEncrypted(rs.getString("title")),
                        rs.getInt("source_version"),
                        cipherService.decrypt(rs.getString("body_cipher"))
                ),
                tenantId, userId
        );
        List<String> normTerms = terms.stream()
                .filter(t -> t != null && !t.isBlank())
                .map(MemoryKeyNormalizer::normalizeKey)
                .toList();
        return candidates.stream()
                .filter(hit -> {
                    String hay = MemoryKeyNormalizer.normalizeKey(hit.title() + " " + hit.summaryText());
                    return normTerms.stream().anyMatch(hay::contains);
                })
                .limit(5)
                .toList();
    }

    public MemoryRecord findSlotForProposal(
            String tenantId, String userId, String type, String scopeKind, String scopeId, String normalizedKey) {
        if (!tableExists()) {
            return null;
        }
        String sql = """
                SELECT i.id, i.active_version, i.type, i.scope_kind, i.scope_id,
                       i.normalized_key, i.display_key, i.expires_at, i.state,
                       v.typed_value, v.target_flow_id, v.target_stage_id, v.source_message_id
                FROM memory_v2.memory_item i
                LEFT JOIN memory_v2.memory_version v
                  ON v.tenant_id = i.tenant_id AND v.user_id = i.user_id
                 AND v.item_id = i.id AND v.version = i.active_version
                WHERE i.tenant_id = ? AND i.user_id = ?
                  AND i.type = ? AND i.scope_kind = ? AND i.scope_id = ? AND i.normalized_key = ?
                """;
        List<MemoryRecord> list = jdbcTemplate.query(
                sql, this::mapRecord, tenantId, userId, type, scopeKind, scopeId, normalizedKey
        );
        return list.isEmpty() ? null : list.getFirst();
    }

    public static Integer parsePreferenceLimit(MemoryRecord rec) {
        if (rec == null || rec.typedValue() == null) {
            return null;
        }
        try {
            int val = Integer.parseInt(rec.typedValue().trim());
            return (val >= 1 && val <= 50) ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private List<MemoryRecord> loadAllActiveByType(String tenantId, String userId, String type) {
        String sql = """
                SELECT i.id, i.active_version, i.type, i.scope_kind, i.scope_id,
                       i.normalized_key, i.display_key, i.expires_at,
                       v.typed_value, v.target_flow_id, v.target_stage_id, v.source_message_id
                FROM memory_v2.memory_item i
                JOIN memory_v2.memory_version v
                  ON v.tenant_id = i.tenant_id AND v.user_id = i.user_id
                 AND v.item_id = i.id AND v.version = i.active_version
                WHERE i.tenant_id = ? AND i.user_id = ?
                  AND i.type = ? AND i.state = 'ACTIVE'
                  AND (i.expires_at IS NULL OR i.expires_at > CURRENT_TIMESTAMP)
                ORDER BY i.updated_at DESC
                """;
        return jdbcTemplate.query(sql, this::mapRecord, tenantId, userId, type);
    }

    private boolean tableExists() {
        String reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.memory_item')", String.class);
        return reg != null;
    }

    private MemoryRecord mapRecord(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Timestamp exp = rs.getTimestamp("expires_at");
        OffsetDateTime expTime = exp == null ? null : OffsetDateTime.ofInstant(exp.toInstant(), ZoneOffset.UTC);
        String state = "ACTIVE";
        var meta = rs.getMetaData();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            if ("state".equalsIgnoreCase(meta.getColumnLabel(i))) {
                state = rs.getString(i);
                break;
            }
        }
        return new MemoryRecord(
                rs.getObject("id", UUID.class),
                rs.getInt("active_version"),
                rs.getString("type"),
                rs.getString("scope_kind"),
                rs.getString("scope_id"),
                rs.getString("normalized_key"),
                rs.getString("display_key"),
                cipherService.decryptIfEncrypted(rs.getString("typed_value")),
                rs.getString("target_flow_id"),
                rs.getString("target_stage_id"),
                rs.getObject("source_message_id", UUID.class),
                expTime,
                state
        );
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
