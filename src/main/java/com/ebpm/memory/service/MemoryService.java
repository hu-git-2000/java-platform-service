package com.ebpm.memory.service;

import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.MemoryDtos.*;
import com.ebpm.memory.model.UserContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 个人长期记忆核心服务（对应表：agent_user_memory、agent_memory_audit、agent_session）
 * <p>
 * 涵盖核心能力：
 * 1. Push 预加载：按常驻或当前页面流程作用域筛选记忆，结合热度衰减排序并按字符/条数预算截断；
 * 2. Pull 按需检索：关键词模糊检索个人冷记忆与历史归档会话摘要，并实时累加命中热度；
 * 3. 槽位幂等写入（UPSERT）与删除：基于 (tenant_id, user_id, memory_key) 避免重复记忆，并自动记审计流水；
 * 4. 时光机回滚：依据审计流水中的 old_value JSON 快照，将任意误改或误删的记忆还原到变更前状态。
 */
@Service
public class MemoryService {

    /** Spring JDBC 操作模板 */
    private final JdbcTemplate jdbcTemplate;
    /** Jackson 3 JSON 工具，用于将 MemorySnapshot 序列化/反序列化存入审计表 */
    private final ObjectMapper objectMapper;

    public MemoryService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * 1. Push 热记忆预加载：筛选 (常驻 OR 匹配当前页面 flowId) -> 计算时间衰减分 -> 预算闸门截断
     *
     * @param flowId   当前用户正在查看的业务流程编码（如 "P02"，可为空）
     * @param maxItems 允许注入 Prompt 的最大记忆条数上限
     * @param maxChars 允许注入 Prompt 的最大字符数预算
     * @return 包含已选中记忆、因预算被丢弃记忆及字符占用统计的 PushMemoryBundle
     */
    public PushMemoryBundle loadPushMemories(String flowId, int maxItems, int maxChars) {
        // 获取当前已鉴权的用户身份（保证多租户与用户隔离）
        UserContext ctx = UserContextHolder.get();
        String safeFlowId = flowId == null ? "" : flowId.trim();

        // 筛选规则：必须是当前租户当前用户的记忆，且满足“常驻(is_always_on=TRUE)”或“精准绑定当前流程(scope_ref=flowId)”
        String sql = """
                SELECT id, memory_type, slot_topic, memory_key, memory_value, scope_ref,
                       is_always_on, source_msg, hit_count, last_used_at, updated_at
                FROM agent_user_memory
                WHERE tenant_id = ? AND user_id = ?
                  AND (is_always_on = TRUE OR (? <> '' AND scope_ref = ?))
                """;

        Instant now = Instant.now();
        // 查询候选集并实时计算每条记忆的衰减分 decayScore
        List<UserMemoryView> candidates = jdbcTemplate.query(
                sql,
                memoryRowMapper(now, safeFlowId),
                ctx.tenantId(), ctx.userId(), safeFlowId, safeFlowId
        );

        // 按衰减分从高到低排序（优先注入高频、最近使用且匹配当前流程的记忆）
        candidates.sort(Comparator.comparingDouble(UserMemoryView::decayScore).reversed());

        // 预算闸门控制（参考 Hindsight 设计：绝不让记忆无限膨胀撑爆大模型 Prompt 上下文）
        List<UserMemoryView> selected = new ArrayList<>();
        List<UserMemoryView> dropped = new ArrayList<>();
        int usedChars = 0;

        for (UserMemoryView item : candidates) {
            // 估算该条记忆拼入提示词后的字符数（额外 +20 用于预留键值分隔符、换行与前缀格式字符）
            int itemChars = item.memoryKey().length() + item.memoryValue().length() + 20;
            // 同时满足“条数未超限”且“累加字符数不超预算”才入选，否则放入被截断列表
            if (selected.size() < maxItems && usedChars + itemChars <= maxChars) {
                selected.add(item);
                usedChars += itemChars;
            } else {
                dropped.add(item);
            }
        }
        return new PushMemoryBundle(selected, dropped, usedChars, maxChars);
    }

    /**
     * 2. 查询当前登录人的全部长期记忆（供前端记忆管理面板全量展示）
     *
     * @return 当前用户的全部记忆列表（按最后更新时间倒序排列）
     */
    public List<UserMemoryView> listMyMemories() {
        UserContext ctx = UserContextHolder.get();
        Instant now = Instant.now();
        List<UserMemoryView> list = jdbcTemplate.query(
                """
                SELECT id, memory_type, slot_topic, memory_key, memory_value, scope_ref,
                       is_always_on, source_msg, hit_count, last_used_at, updated_at
                FROM agent_user_memory
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY updated_at DESC
                """,
                memoryRowMapper(now, ""),
                ctx.tenantId(), ctx.userId()
        );
        return list;
    }

    /**
     * 3. Pull 按需检索（③ 个人冷记忆 + ④ 历史归档会话摘要），命中后自动增加热度计数
     *
     * @param query 搜索关键词（为空时按热度与时间拉取最近记录）
     * @return 同时包含匹配的个人长期记忆列表和已归档历史会话经验的检索结果
     */
    @Transactional // 包含查询后的 hit_count 更新，开启事务保证一致性
    public MemorySearchResult searchMemories(String query) {
        UserContext ctx = UserContextHolder.get();
        String q = query == null ? "" : query.trim();
        String likePattern = "%" + q + "%";
        Instant now = Instant.now();

        // 在当前用户的长期记忆中，使用 PostgreSQL 大小写不敏感模糊匹配（ILIKE）检索 key/value/topic/scope，最多取 10 条
        List<UserMemoryView> matchedMemories = jdbcTemplate.query(
                """
                SELECT id, memory_type, slot_topic, memory_key, memory_value, scope_ref,
                       is_always_on, source_msg, hit_count, last_used_at, updated_at
                FROM agent_user_memory
                WHERE tenant_id = ? AND user_id = ?
                  AND (? = '' OR memory_key ILIKE ? OR memory_value ILIKE ? OR slot_topic ILIKE ? OR scope_ref ILIKE ?)
                ORDER BY hit_count DESC, last_used_at DESC
                LIMIT 10
                """,
                memoryRowMapper(now, ""),
                ctx.tenantId(), ctx.userId(), q, likePattern, likePattern, likePattern, likePattern
        );

        // 命中记忆时刷新热度与最后使用时间（用于抑制长期未用记忆的衰减，常用记忆会越用越靠前）
        for (UserMemoryView mem : matchedMemories) {
            jdbcTemplate.update(
                    "UPDATE agent_user_memory SET hit_count = hit_count + 1, last_used_at = CURRENT_TIMESTAMP " +
                            "WHERE id = ? AND tenant_id = ? AND user_id = ?",
                    mem.id(), ctx.tenantId(), ctx.userId()
            );
        }

        // 同时检索当前用户已归档且有摘要的历史会话，作为 ④ 历史经历层返回给大模型参考（最多 5 条）
        List<ArchivedExperience> experiences = jdbcTemplate.query(
                """
                SELECT session_id, title, rolling_summary, updated_at
                FROM agent_session
                WHERE tenant_id = ? AND user_id = ? AND is_archived = TRUE
                  AND rolling_summary <> ''
                  AND (? = '' OR title ILIKE ? OR rolling_summary ILIKE ?)
                ORDER BY updated_at DESC
                LIMIT 5
                """,
                (rs, rowNum) -> new ArchivedExperience(
                        rs.getString("session_id"),
                        rs.getString("title"),
                        rs.getString("rolling_summary"),
                        rs.getTimestamp("updated_at")
                ),
                ctx.tenantId(), ctx.userId(), q, likePattern, likePattern
        );

        return new MemorySearchResult(matchedMemories, experiences);
    }

    /**
     * 4. 槽位 UPSERT（防冲突覆盖）+ 同步写变更审计表
     *
     * @param req          新增或更新记忆请求体
     * @param operatorType 操作来源（AGENT_TOOL 大模型工具自动写入 | USER_UI 用户界面手动维护）
     * @return 写入或更新后的完整记忆视图
     */
    @Transactional // 保证写记忆表与写审计表同成功或同回滚
    public UserMemoryView upsertMemory(MemoryUpsertRequest req, String operatorType) {
        UserContext ctx = UserContextHolder.get();
        String key = req.memoryKey() == null ? "" : req.memoryKey().trim();
        String val = req.memoryValue() == null ? "" : req.memoryValue().trim();
        // 必填校验：槽位键和记忆值缺一不可，否则返回 HTTP 400
        if (key.isEmpty() || val.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "memoryKey 和 memoryValue 不能为空");
        }

        // 规范化默认值：类型默认 PREFERENCE，主题默认 general，作用域默认 GLOBAL
        String memType = normalizeType(req.memoryType());
        String topic = (req.slotTopic() == null || req.slotTopic().isBlank()) ? "general" : req.slotTopic().trim();
        String scope = (req.scopeRef() == null || req.scopeRef().isBlank()) ? "GLOBAL" : req.scopeRef().trim();
        // 若未显式指定 isAlwaysOn：偏好类(PREFERENCE)默认常驻注入，别名/经验默认按需或按作用域加载
        boolean alwaysOn = req.isAlwaysOn() != null ? req.isAlwaysOn() : "PREFERENCE".equals(memType);
        String sourceMsg = req.sourceMsg() == null ? "" : req.sourceMsg().trim();

        // 先查一次旧快照：存在则本次审计记为 UPDATE，不存在则记为 ADD
        MemorySnapshot oldSnap = findSnapshotByKey(ctx, key);
        String event = (oldSnap == null) ? "ADD" : "UPDATE";

        // 利用 PostgreSQL 的 ON CONFLICT ... DO UPDATE 实现幂等槽位覆盖，并通过 RETURNING id 拿回主键
        Long memoryId = jdbcTemplate.queryForObject(
                """
                INSERT INTO agent_user_memory (
                    tenant_id, user_id, memory_type, slot_topic, memory_key,
                    memory_value, scope_ref, is_always_on, source_msg,
                    hit_count, last_used_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                ON CONFLICT (tenant_id, user_id, memory_key)
                DO UPDATE SET
                    memory_type  = EXCLUDED.memory_type,
                    slot_topic   = EXCLUDED.slot_topic,
                    memory_value = EXCLUDED.memory_value,
                    scope_ref    = EXCLUDED.scope_ref,
                    is_always_on = EXCLUDED.is_always_on,
                    source_msg   = EXCLUDED.source_msg,
                    updated_at   = CURRENT_TIMESTAMP
                RETURNING id
                """,
                Long.class,
                ctx.tenantId(), ctx.userId(), memType, topic, key, val, scope, alwaysOn, sourceMsg
        );

        // 构造变更后的新快照，并将 old/new JSON 同时写入 agent_memory_audit 审计流水
        MemorySnapshot newSnap = new MemorySnapshot(memType, topic, key, val, scope, alwaysOn);
        writeAudit(ctx, memoryId, key, event, toJson(oldSnap), toJson(newSnap), operatorType, sourceMsg);

        return findViewById(ctx, memoryId);
    }

    /**
     * 5. 删除记忆 + 记录 DELETE 审计（把删前快照保存在审计表 old_value，可被时光机复活）
     *
     * @param memoryKey    待删除的记忆槽位键
     * @param operatorType 操作来源（AGENT_TOOL | USER_UI）
     * @param sourceMsg    触发删除的说明或原消息
     * @return true=找到并删除成功；false=当前用户名下不存在该 memoryKey
     */
    @Transactional
    public boolean deleteMemory(String memoryKey, String operatorType, String sourceMsg) {
        UserContext ctx = UserContextHolder.get();
        String key = memoryKey == null ? "" : memoryKey.trim();

        // 先按租户+用户+key查出完整记录，既校验归属权限也用于记录删除前快照
        List<UserMemoryView> existing = jdbcTemplate.query(
                """
                SELECT id, memory_type, slot_topic, memory_key, memory_value, scope_ref,
                       is_always_on, source_msg, hit_count, last_used_at, updated_at
                FROM agent_user_memory
                WHERE tenant_id = ? AND user_id = ? AND memory_key = ?
                """,
                memoryRowMapper(Instant.now(), ""),
                ctx.tenantId(), ctx.userId(), key
        );
        if (existing.isEmpty()) {
            return false;
        }

        UserMemoryView target = existing.getFirst();
        // 物理删除该记忆条目（带 tenant_id 和 user_id 条件防越权）
        jdbcTemplate.update(
                "DELETE FROM agent_user_memory WHERE id = ? AND tenant_id = ? AND user_id = ?",
                target.id(), ctx.tenantId(), ctx.userId()
        );

        // 将删除前快照写入审计表 old_value，new_value 置为 null
        MemorySnapshot oldSnap = new MemorySnapshot(
                target.memoryType(), target.slotTopic(), target.memoryKey(),
                target.memoryValue(), target.scopeRef(), target.isAlwaysOn()
        );
        writeAudit(ctx, target.id(), key, "DELETE", toJson(oldSnap), null, operatorType,
                sourceMsg == null ? "" : sourceMsg);
        return true;
    }

    /**
     * 6. 查看我的记忆审计流水（按时间/主键倒序返回最近 50 条）
     *
     * @return 当前用户的记忆变更审计记录列表
     */
    public List<MemoryAuditView> listMyAudits() {
        UserContext ctx = UserContextHolder.get();
        return jdbcTemplate.query(
                """
                SELECT id, memory_id, memory_key, event, old_value, new_value,
                       operator_type, source_msg, created_at
                FROM agent_memory_audit
                WHERE tenant_id = ? AND user_id = ?
                ORDER BY id DESC
                LIMIT 50
                """,
                (rs, rowNum) -> new MemoryAuditView(
                        rs.getLong("id"),
                        rs.getObject("memory_id", Long.class),
                        rs.getString("memory_key"),
                        rs.getString("event"),
                        rs.getString("old_value"),
                        rs.getString("new_value"),
                        rs.getString("operator_type"),
                        rs.getString("source_msg"),
                        rs.getTimestamp("created_at")
                ),
                ctx.tenantId(), ctx.userId()
        );
    }

    /**
     * 7. 时光机回滚：恢复到某条审计记录发生之前的 old_value 状态（严格校验本人权限）
     *
     * @param auditId 要回滚的目标审计流水 ID
     * @return 回滚结果提示文案
     */
    @Transactional
    public String rollbackAudit(Long auditId) {
        UserContext ctx = UserContextHolder.get();
        // 查询目标审计记录，必须同时校验 tenant_id 与 user_id，防止回滚到他人审计流水
        List<MemoryAuditView> audits = jdbcTemplate.query(
                """
                SELECT id, memory_id, memory_key, event, old_value, new_value,
                       operator_type, source_msg, created_at
                FROM agent_memory_audit
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                (rs, rowNum) -> new MemoryAuditView(
                        rs.getLong("id"),
                        rs.getObject("memory_id", Long.class),
                        rs.getString("memory_key"),
                        rs.getString("event"),
                        rs.getString("old_value"),
                        rs.getString("new_value"),
                        rs.getString("operator_type"),
                        rs.getString("source_msg"),
                        rs.getTimestamp("created_at")
                ),
                auditId, ctx.tenantId(), ctx.userId()
        );

        if (audits.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到属于当前用户的审计记录 #" + auditId);
        }

        MemoryAuditView targetAudit = audits.getFirst();
        String key = targetAudit.memoryKey();
        // 记录回滚前这一刻数据库里的现状，用于写本次 ROLLBACK 审计的 old_value
        MemorySnapshot currentSnap = findSnapshotByKey(ctx, key);
        String reason = "回滚审计记录 #" + auditId + " (" + targetAudit.event() + ")";

        if (targetAudit.oldValue() == null || targetAudit.oldValue().isBlank()) {
            // 情况 A：原事件是 ADD（或变更前本身没有这条记忆）-> 回滚即为撤销并删除该记忆
            jdbcTemplate.update(
                    "DELETE FROM agent_user_memory WHERE tenant_id = ? AND user_id = ? AND memory_key = ?",
                    ctx.tenantId(), ctx.userId(), key
            );
            writeAudit(ctx, targetAudit.memoryId(), key, "ROLLBACK", toJson(currentSnap), null, "USER_UI", reason);
            return "已回滚 ADD 操作，撤销了记忆 [" + key + "]";
        } else {
            // 情况 B：原事件是 UPDATE / DELETE / ROLLBACK -> 反序列化 old_value 快照，重新写入或复活记忆
            MemorySnapshot restoreSnap = fromJson(targetAudit.oldValue());
            Long restoredId = jdbcTemplate.queryForObject(
                    """
                    INSERT INTO agent_user_memory (
                        tenant_id, user_id, memory_type, slot_topic, memory_key,
                        memory_value, scope_ref, is_always_on, source_msg,
                        hit_count, last_used_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    ON CONFLICT (tenant_id, user_id, memory_key)
                    DO UPDATE SET
                        memory_type  = EXCLUDED.memory_type,
                        slot_topic   = EXCLUDED.slot_topic,
                        memory_value = EXCLUDED.memory_value,
                        scope_ref    = EXCLUDED.scope_ref,
                        is_always_on = EXCLUDED.is_always_on,
                        source_msg   = EXCLUDED.source_msg,
                        updated_at   = CURRENT_TIMESTAMP
                    RETURNING id
                    """,
                    Long.class,
                    ctx.tenantId(), ctx.userId(),
                    restoreSnap.memoryType(), restoreSnap.slotTopic(), restoreSnap.memoryKey(),
                    restoreSnap.memoryValue(), restoreSnap.scopeRef(), restoreSnap.isAlwaysOn(), reason
            );
            // 记录一条新的 ROLLBACK 审计流水（回滚本身也可再次被审计与回滚）
            writeAudit(ctx, restoredId, key, "ROLLBACK", toJson(currentSnap), targetAudit.oldValue(), "USER_UI", reason);
            return "已将记忆 [" + key + "] 还原至变更前状态";
        }
    }

    // ----------------- 内部辅助方法 -----------------

    /**
     * 构造记忆行映射器，并在映射时实时计算 Memori 热度衰减分（decayScore）
     *
     * @param now          当前基准时间
     * @param activeFlowId 当前页面激活的流程 ID（匹配时额外加权 +2.0）
     */
    private RowMapper<UserMemoryView> memoryRowMapper(Instant now, String activeFlowId) {
        return (rs, rowNum) -> {
            int hitCount = rs.getInt("hit_count");
            Timestamp lastUsed = rs.getTimestamp("last_used_at");
            String scopeRef = rs.getString("scope_ref");

            // Memori 热度衰减公式：Score = (hit + 1) / (1 + days * 0.1) + 当前页精确命中加权
            // 含义：命中次数越多分越高；距离上次使用天数越多分越低；当前正在看该流程时直接加 2.0 分置顶
            double daysSince = lastUsed == null ? 0.0
                    : Math.max(0.0, Duration.between(lastUsed.toInstant(), now).toHours() / 24.0);
            double score = (hitCount + 1.0) / (1.0 + daysSince * 0.1);
            if (!activeFlowId.isEmpty() && activeFlowId.equals(scopeRef)) {
                score += 2.0;
            }
            // 保留两位小数
            double roundedScore = Math.round(score * 100.0) / 100.0;

            return new UserMemoryView(
                    rs.getLong("id"),
                    rs.getString("memory_type"),
                    rs.getString("slot_topic"),
                    rs.getString("memory_key"),
                    rs.getString("memory_value"),
                    scopeRef,
                    rs.getBoolean("is_always_on"),
                    rs.getString("source_msg"),
                    hitCount,
                    lastUsed,
                    rs.getTimestamp("updated_at"),
                    roundedScore
            );
        };
    }

    /**
     * 按 memoryKey 查询当前记忆的轻量级快照（用于审计记录 old_value）
     */
    private MemorySnapshot findSnapshotByKey(UserContext ctx, String memoryKey) {
        List<MemorySnapshot> list = jdbcTemplate.query(
                """
                SELECT memory_type, slot_topic, memory_key, memory_value, scope_ref, is_always_on
                FROM agent_user_memory
                WHERE tenant_id = ? AND user_id = ? AND memory_key = ?
                """,
                (rs, rowNum) -> new MemorySnapshot(
                        rs.getString("memory_type"),
                        rs.getString("slot_topic"),
                        rs.getString("memory_key"),
                        rs.getString("memory_value"),
                        rs.getString("scope_ref"),
                        rs.getBoolean("is_always_on")
                ),
                ctx.tenantId(), ctx.userId(), memoryKey
        );
        return list.isEmpty() ? null : list.getFirst();
    }

    /**
     * 按主键 ID 查回完整的记忆视图（含数据库自动生成的 id 和时间戳）
     */
    private UserMemoryView findViewById(UserContext ctx, Long id) {
        return jdbcTemplate.queryForObject(
                """
                SELECT id, memory_type, slot_topic, memory_key, memory_value, scope_ref,
                       is_always_on, source_msg, hit_count, last_used_at, updated_at
                FROM agent_user_memory
                WHERE id = ? AND tenant_id = ? AND user_id = ?
                """,
                memoryRowMapper(Instant.now(), ""),
                id, ctx.tenantId(), ctx.userId()
        );
    }

    /**
     * 写入一条记忆变更审计流水到 agent_memory_audit
     */
    private void writeAudit(UserContext ctx, Long memoryId, String memoryKey, String event,
                            String oldJson, String newJson, String operatorType, String sourceMsg) {
        jdbcTemplate.update(
                """
                INSERT INTO agent_memory_audit (
                    memory_id, tenant_id, user_id, memory_key, event,
                    old_value, new_value, operator_type, source_msg
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                memoryId, ctx.tenantId(), ctx.userId(), memoryKey, event,
                oldJson, newJson, operatorType, sourceMsg
        );
    }

    /**
     * 规范化记忆类型枚举：仅允许 PREFERENCE / ALIAS / EXPERIENCE，其余非法或空值统一兜底为 PREFERENCE
     */
    private String normalizeType(String type) {
        if (type == null || type.isBlank()) {
            return "PREFERENCE";
        }
        String upper = type.trim().toUpperCase(Locale.ROOT);
        if (!upper.equals("PREFERENCE") && !upper.equals("ALIAS") && !upper.equals("EXPERIENCE")) {
            return "PREFERENCE";
        }
        return upper;
    }

    /**
     * 将记忆快照序列化为 JSON 字符串（null 返回 null，用于表示 ADD 前无旧值或 DELETE 后无新值）
     */
    private String toJson(MemorySnapshot snap) {
        return snap == null ? null : objectMapper.writeValueAsString(snap);
    }

    /**
     * 将审计表中的 JSON 快照反序列化回 MemorySnapshot 对象（用于时光机回滚还原）
     */
    private MemorySnapshot fromJson(String json) {
        return objectMapper.readValue(json, MemorySnapshot.class);
    }
}