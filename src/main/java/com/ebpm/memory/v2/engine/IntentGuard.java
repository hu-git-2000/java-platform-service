package com.ebpm.memory.v2.engine;

import com.ebpm.memory.v2.engine.MemoryEngineModels.MemoryRecord;
import com.ebpm.memory.v2.engine.MemoryEngineModels.MutationDraft;
import com.ebpm.memory.v2.gateway.TicketGateway.FlowCatalogEntry;
import com.ebpm.memory.v2.model.V2Dtos.MutationDto;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 意图误判防护组件：
 * 1. 验证用户原话摘录真实性、数字一致性、引用来源有效性；
 * 2. 将“本轮执行参数”与“长期变更提案”拆开裁决，识别否定、引述与疑问句中的误提案；
 * 3. 不替代大模型做自由文本分类，只做结构、边界、权限和一致性校验。
 */
@Component
public class IntentGuard {

    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[,，。；;！？?!\\n]");
    private static final List<String> NEGATION_PREFIXES = List.of(
            "没说", "没有说", "不是说", "并不是", "别改", "不要改", "不改", "别记", "不要记", "不要保存", "不是"
    );
    private static final List<String> ONE_OFF_MARKERS = List.of(
            "这次", "本次", "这一回", "仅这次", "就这次", "就这一回", "先看"
    );
    private static final List<String> PERSISTENT_MARKERS = List.of(
            "以后", "每次", "默认", "长期", "总是", "往后", "一直"
    );

    public record LimitDecision(
            boolean valid,
            Integer limit,
            String originLabel,
            MemoryRecord appliedRecord,
            String errorReason
    ) {}

    public record MutationCheckResult(
            boolean accepted,
            boolean suppressed,
            boolean alreadyEffective,
            MutationDraft draft,
            String noticeReason,
            String clarifyMissing
    ) {}

    /**
     * 严格按“本轮明确指定 > 当前流程生效偏好 > 全局生效偏好 > 平台默认 20”裁决展示条数。
     */
    public LimitDecision resolveLimit(
            String metric,
            Integer explicitLimit,
            String limitExcerpt,
            String userMessage,
            MemoryRecord flowPref,
            MemoryRecord globalPref) {
        if ("COUNT".equals(metric)) {
            if (explicitLimit != null) {
                return new LimitDecision(false, null, null, null, "计数请求禁止携带展示条数上限");
            }
            return new LimitDecision(true, null, "COUNT_ALL", null, null);
        }

        if (explicitLimit != null) {
            if (explicitLimit < 1 || explicitLimit > 50) {
                return new LimitDecision(false, null, null, null, "展示条数必须位于 1 到 50 之间");
            }
            if (!MemoryKeyNormalizer.containsExcerpt(userMessage, limitExcerpt)) {
                return new LimitDecision(false, null, null, null, "本轮展示条数缺少真实的用户原话依据");
            }
            if (!MemoryKeyNormalizer.excerptMatchesNumber(limitExcerpt, explicitLimit)) {
                return new LimitDecision(false, null, null, null, "本轮展示条数与原话摘录中的数值不一致");
            }
            if (isQuestionOrNegatedClause(userMessage, limitExcerpt)) {
                return new LimitDecision(false, null, null, null, "原话中的数字位于疑问或否定语境，不能直接当作展示上限");
            }
            return new LimitDecision(true, explicitLimit, "本轮用户明确指定", null, null);
        }

        Integer flowVal = MemoryReader.parsePreferenceLimit(flowPref);
        if (flowVal != null) {
            return new LimitDecision(true, flowVal, "当前流程已确认偏好", flowPref, null);
        }
        Integer globalVal = MemoryReader.parsePreferenceLimit(globalPref);
        if (globalVal != null) {
            return new LimitDecision(true, globalVal, "个人全局已确认偏好", globalPref, null);
        }
        return new LimitDecision(true, 20, "平台默认上限", null, null);
    }

    /**
     * 校验长期变更提案：不合法或处于非 NORMAL 模式时返回 suppressed / clarify，不自动生效。
     */
    public MutationCheckResult evaluateMutation(
            String mode,
            MutationDto mutation,
            String userMessage,
            List<FlowCatalogEntry> authorizedFlows,
            MemoryRecord existingSlot) {
        if (mutation == null) {
            return new MutationCheckResult(false, false, false, null, null, null);
        }
        if (!"NORMAL".equals(mode)) {
            return new MutationCheckResult(false, true, false, null, "当前对话模式禁止提出或保存长期变更，长期设置未变。", null);
        }

        String op = mutation.operation();
        String type = mutation.type();
        if (("CREATE".equals(op) || "REPLACE".equals(op)) && (mutation.value() == null || mutation.value().isBlank())) {
            return new MutationCheckResult(false, true, false, null, "长期变更提案缺少目标值，已忽略该变更。", "MEMORY_VALUE");
        }

        if (!MemoryKeyNormalizer.containsExcerpt(userMessage, mutation.sourceExcerpt())) {
            return new MutationCheckResult(false, true, false, null, "提案摘录未在当前用户原话中找到，已拦截该提案。", null);
        }

        if (!"REVOKE".equals(op) && isQuestionOrNegatedClause(userMessage, mutation.sourceExcerpt())) {
            return new MutationCheckResult(false, true, false, null, "检测到否定、引述或疑问语境，长期默认设置未修改。", null);
        }

        ParsedScope parsedScope = parseAndAuthorizeScope(mutation.scope(), authorizedFlows);
        if (!parsedScope.valid()) {
            return new MutationCheckResult(false, true, false, null, "长期记忆作用域不明确或未授权，请指明适用全局还是具体流程。", "MEMORY_SCOPE");
        }

        String displayKey = MemoryKeyNormalizer.displayKey(mutation.key());
        String normKey = MemoryKeyNormalizer.normalizeKey(mutation.key());
        String normalizedValue = mutation.value() == null ? null : mutation.value().trim();

        if ("PREFERENCE".equals(type)) {
            if (!MemoryReader.PREF_LIMIT_KEY.equals(normKey)) {
                return new MutationCheckResult(false, true, false, null, "当前首版仅支持登记展示条数偏好（ticket.list.limit），未更改其他偏好。", null);
            }
            if (!"REVOKE".equals(op) && isOneOffWithoutPersistentIntent(mutation.sourceExcerpt())) {
                return new MutationCheckResult(false, true, false, null, "检测到单次展示口径描述，未修改长期默认设置。", null);
            }
            if (!"REVOKE".equals(op)) {
                int parsedVal;
                try {
                    parsedVal = Integer.parseInt(normalizedValue);
                } catch (NumberFormatException ex) {
                    return new MutationCheckResult(false, true, false, null, "展示条数偏好值必须为 1 至 50 的整数。", "MEMORY_VALUE");
                }
                if (parsedVal < 1 || parsedVal > 50) {
                    return new MutationCheckResult(false, true, false, null, "展示条数偏好必须在 1 至 50 之间。", "MEMORY_VALUE");
                }
                if (!MemoryKeyNormalizer.excerptMatchesNumber(mutation.sourceExcerpt(), parsedVal)) {
                    return new MutationCheckResult(false, true, false, null, "提案数值与摘录原话不一致，已阻止错误提案。", null);
                }
                normalizedValue = Integer.toString(parsedVal);
            }
        } else if ("ALIAS".equals(type) && !"REVOKE".equals(op)) {
            String targetFlowId = mutation.targetFlowId();
            if (targetFlowId == null || targetFlowId.isBlank()) {
                return new MutationCheckResult(false, true, false, null, "业务简称提案必须绑定明确的已授权目标流程。", "FLOW");
            }
            FlowCatalogEntry targetFlow = authorizedFlows.stream()
                    .filter(f -> f.flowId().equals(targetFlowId.trim()))
                    .findFirst()
                    .orElse(null);
            if (targetFlow == null) {
                return new MutationCheckResult(false, true, false, null, "目标流程不存在或无权访问，简称提案未生成。", null);
            }
            if (mutation.targetStageId() != null && !mutation.targetStageId().isBlank()
                    && !targetFlow.stages().contains(mutation.targetStageId().trim())) {
                return new MutationCheckResult(false, true, false, null, "目标流程中不存在指定环节，简称提案未生成。", null);
            }
        }

        boolean slotActive = existingSlot != null
                && "ACTIVE".equals(existingSlot.state())
                && existingSlot.version() > 0;
        int expectedVersion = existingSlot == null ? 0 : existingSlot.version();
        String oldValue = slotActive ? existingSlot.typedValue() : null;

        if ("REVOKE".equals(op)) {
            if (!slotActive) {
                return new MutationCheckResult(false, true, false, null, "未找到可撤销的生效个人记忆。", null);
            }
            MutationDraft draft = new MutationDraft(
                    op, type, displayKey, normKey, parsedScope.canonicalScope(),
                    parsedScope.scopeKind(), parsedScope.scopeId(), oldValue, null,
                    null, null, mutation.sourceExcerpt().trim(), expectedVersion
            );
            return new MutationCheckResult(true, false, false, draft, null, null);
        }

        if (slotActive && normalizedValue != null && normalizedValue.equals(existingSlot.typedValue())) {
            return new MutationCheckResult(false, false, true, null, "该长期记忆已是当前生效设置（v" + expectedVersion + "），无需重复创建提案。", null);
        }

        String effectiveOp = !slotActive ? "CREATE" : "REPLACE";
        MutationDraft draft = new MutationDraft(
                effectiveOp, type, displayKey, normKey, parsedScope.canonicalScope(),
                parsedScope.scopeKind(), parsedScope.scopeId(), oldValue, normalizedValue,
                mutation.targetFlowId(), mutation.targetStageId(),
                mutation.sourceExcerpt().trim(), expectedVersion
        );
        return new MutationCheckResult(true, false, false, draft, null, null);
    }

    private static boolean isOneOffWithoutPersistentIntent(String excerpt) {
        if (excerpt == null) {
            return false;
        }
        String norm = MemoryKeyNormalizer.normalizeForExcerpt(excerpt);
        boolean hasOneOff = ONE_OFF_MARKERS.stream().anyMatch(norm::contains);
        boolean hasPersistent = PERSISTENT_MARKERS.stream().anyMatch(norm::contains);
        return hasOneOff && !hasPersistent;
    }

    /**
     * 检查摘录所在分句是否包含明确否定前缀、引号引述或疑问句结尾。
     */
    boolean isQuestionOrNegatedClause(String userMessage, String excerpt) {
        if (userMessage == null || excerpt == null) {
            return false;
        }
        String normExcerpt = MemoryKeyNormalizer.normalizeForExcerpt(CLAUSE_SPLIT.matcher(excerpt).replaceAll(""));
        if (normExcerpt.isEmpty()) {
            return false;
        }
        if (excerpt.contains("？") || excerpt.contains("?")) {
            return true;
        }

        var matcher = CLAUSE_SPLIT.matcher(userMessage);
        int cursor = 0;
        while (cursor <= userMessage.length()) {
            boolean foundDelim = matcher.find(cursor);
            int clauseEnd = foundDelim ? matcher.start() : userMessage.length();
            char delim = foundDelim ? userMessage.charAt(clauseEnd) : '\0';
            String rawClause = userMessage.substring(cursor, clauseEnd).trim();
            cursor = foundDelim ? matcher.end() : userMessage.length() + 1;

            String normClause = MemoryKeyNormalizer.normalizeForExcerpt(rawClause);
            if (!normClause.contains(normExcerpt)) {
                continue;
            }
            // 引号包裹
            if (rawClause.contains("“") || rawClause.contains("”") || rawClause.contains("\"")
                    || rawClause.contains("「") || rawClause.contains("」")) {
                return true;
            }
            // 疑问语气（看分隔符或末尾“吗/么”）
            if (delim == '？' || delim == '?' || normClause.endsWith("吗") || normClause.endsWith("么")) {
                return true;
            }
            int pos = normClause.indexOf(normExcerpt);
            String before = normClause.substring(0, pos);
            for (String neg : NEGATION_PREFIXES) {
                if (before.contains(neg)) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    private record ParsedScope(boolean valid, String canonicalScope, String scopeKind, String scopeId) {}

    private ParsedScope parseAndAuthorizeScope(String rawScope, List<FlowCatalogEntry> authorizedFlows) {
        if (rawScope == null || rawScope.isBlank()) {
            return new ParsedScope(false, null, null, null);
        }
        String trimmed = rawScope.trim();
        if ("GLOBAL".equalsIgnoreCase(trimmed)) {
            return new ParsedScope(true, "GLOBAL", "GLOBAL", "GLOBAL");
        }
        if (trimmed.toUpperCase(Locale.ROOT).startsWith("FLOW:")) {
            String flowId = trimmed.substring(5).trim();
            boolean exists = authorizedFlows.stream().anyMatch(f -> f.flowId().equals(flowId));
            if (exists && !flowId.isEmpty()) {
                return new ParsedScope(true, "FLOW:" + flowId, "FLOW", flowId);
            }
        }
        return new ParsedScope(false, null, null, null);
    }
}
