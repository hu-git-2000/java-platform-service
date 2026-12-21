package com.ebpm.memory.v2.engine;

import com.ebpm.memory.v2.engine.IntentGuard.LimitDecision;
import com.ebpm.memory.v2.engine.IntentGuard.MutationCheckResult;
import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.gateway.TicketGateway.FlowCatalogEntry;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryCriteria;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.CapabilityRegistry.CapabilityPolicy;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 核心裁决器：校验每一步 StepResponse 的动作、sentRefs、原话依据、字段值一致性、能力策略与范围冲突。
 */
@Component
public class MemoryResolver {

    private static final List<String> REFERENTIAL_HINTS = List.of("这几", "这些", "那几", "那批", "刚才那", "上回那");
    private static final List<String> EXPLICIT_ALL_HINTS = List.of("全部", "所有", "全集", "整批", "一共");
    private static final List<String> EXPLICIT_PAGE_HINTS = List.of("本页", "当前页", "屏幕上", "眼前", "刚显示", "刚才那张");

    private final IntentGuard intentGuard;

    public MemoryResolver(IntentGuard intentGuard) {
        this.intentGuard = intentGuard;
    }

    public Resolution resolve(
            TurnContext ctx,
            RecallSnapshot snap,
            StepResponseDto stepResp,
            List<FlowCatalogEntry> authorizedFlows,
            MemoryRecord existingProposalSlot,
            int remainingReadActions) {
        return resolve(ctx, snap, stepResp, authorizedFlows, existingProposalSlot, remainingReadActions, null);
    }

    public Resolution resolve(
            TurnContext ctx,
            RecallSnapshot snap,
            StepResponseDto stepResp,
            List<FlowCatalogEntry> authorizedFlows,
            MemoryRecord existingProposalSlot,
            int remainingReadActions,
            Map<String, CapabilityPolicy> policies) {
        // 传入实时能力策略时（生产路径由 MemoryEngine 每步重读），以“旧上下文 ∩ 当前启用策略”作为本步有效能力，缺失即拒绝
        if (policies != null) {
            ctx = ctx.withCapabilities(CapabilityKinds.intersect(ctx.capabilities(), policies.keySet()));
        }
        ActionDto decision = stepResp.decision();
        if (decision == null || decision.action() == null) {
            return clarify(ctx, snap, "TASK", "未能确定当前任务意图，请说明你想查询的工单或操作。");
        }
        // 来源类型对应能力已关闭时，即使模型声称已发送该引用也不再视为可核验来源
        // （USE_SOURCE 保留原始引用集合，由 resolveUseSource 明确返回 UNSUPPORTED，而非误报“无记录”）
        Set<String> rawSentRefs = stepResp.sentRefs() == null ? Set.of() : new LinkedHashSet<>(stepResp.sentRefs());
        Set<String> sentRefs = new LinkedHashSet<>();
        for (String ref : rawSentRefs) {
            AuthorizedSource src = ref == null ? null : snap.allowedSourcesByRef().get(ref);
            String cap = src == null ? null : CapabilityKinds.forSourceKind(src.kind());
            if (cap == null || ctx.capabilities().contains(cap)) {
                sentRefs.add(ref);
            }
        }

        return switch (decision.action()) {
            case "LOOKUP_MEMORY" -> resolveLookupMemory(ctx, snap, decision, remainingReadActions);
            case "GET_FLOW" -> resolveGetFlow(ctx, snap, decision, remainingReadActions);
            case "QUERY_TICKETS" -> resolveQueryTickets(ctx, snap, decision, sentRefs, authorizedFlows, existingProposalSlot, policies);
            case "USE_SOURCE" -> resolveUseSource(ctx, snap, decision, rawSentRefs, policies);
            case "PROPOSE" -> resolveStandalonePropose(ctx, snap, decision, authorizedFlows, existingProposalSlot);
            case "CLARIFY" -> resolveClarifyAction(ctx, snap, decision.missing());
            case "NOTICE" -> resolveNoticeAction(ctx, snap, decision, remainingReadActions);
            default -> new Notice("UNSUPPORTED", "不支持的规划动作类型。", List.of());
        };
    }

    private Resolution resolveLookupMemory(TurnContext ctx, RecallSnapshot snap, ActionDto decision, int remainingReadActions) {
        if ("PRIVATE".equals(ctx.mode())) {
            return new Notice("UNSUPPORTED", "当前为临时对话模式，不允许检索个人长期记忆。", List.of());
        }
        String requiredCap = readCapabilityForSourceKind(decision.kind());
        if (requiredCap == null || !ctx.capabilities().contains(requiredCap)) {
            return new Notice("UNSUPPORTED", "当前会话或账户不具备检索该类型长期记忆的能力。", List.of());
        }
        if (remainingReadActions <= 0) {
            return clarify(ctx, snap, "TASK", "已达到单轮检索次数上限，请进一步明确流程名称或查询条件。");
        }
        if (!MemoryKeyNormalizer.containsExcerpt(ctx.message(), decision.excerpt())) {
            return clarify(ctx, snap, "TASK", "请明确需要查找的个人设置、简称或历史主题。");
        }
        return new ContinueLookup(
                "LOOKUP_MEMORY", decision.kind(), decision.query(),
                decision.excerpt(), decision.alternatives(), null, null
        );
    }

    private Resolution resolveGetFlow(TurnContext ctx, RecallSnapshot snap, ActionDto decision, int remainingReadActions) {
        if (!ctx.capabilities().contains("flow.read")) {
            return new Notice("UNSUPPORTED", "当前会话或账户不具备读取流程目录的能力。", List.of());
        }
        if (remainingReadActions <= 0) {
            return clarify(ctx, snap, "FLOW", "已达到单轮目录读取次数上限，请选择需要查询的具体流程。");
        }
        boolean hasId = decision.flowId() != null && !decision.flowId().isBlank();
        boolean hasName = decision.name() != null && !decision.name().isBlank();
        if (hasId == hasName) {
            return clarify(ctx, snap, "FLOW", "请指定要查看的流程名称或流程编码。");
        }
        return new ContinueLookup(
                "GET_FLOW", null, null, null, null, decision.flowId(), decision.name()
        );
    }

    private Resolution resolveQueryTickets(
            TurnContext ctx,
            RecallSnapshot snap,
            ActionDto decision,
            Set<String> sentRefs,
            List<FlowCatalogEntry> authorizedFlows,
            MemoryRecord existingProposalSlot,
            Map<String, CapabilityPolicy> policies) {
        if (decision.basis() == null || decision.filters() == null || decision.metric() == null || decision.scope() == null) {
            return clarify(ctx, snap, "TASK", "缺少工单查询所需的结构化条件依据，请重新说明查询范围。");
        }
        String requiredCap = "COUNT".equals(decision.metric()) ? "tickets.count" : "tickets.list";
        if (!ctx.capabilities().contains(requiredCap)) {
            return new Notice("UNSUPPORTED", "当前会话或账户不具备该工单查询能力，或实时数据源未接入。", List.of());
        }

        QueryBasisDto basis = decision.basis();
        PageDto filters = decision.filters();

        // 0. 若存在能力登记策略，逐项核对允许指标与筛选字段（C03/Q12）
        CapabilityPolicy capPolicy = policies != null ? policies.get(requiredCap) : null;
        if (policies != null && capPolicy == null) {
            return new Notice("UNSUPPORTED", "当前能力登记未开放该工单查询。", List.of());
        }
        if (capPolicy != null) {
            if (!capPolicy.allowedMetrics().isEmpty() && !capPolicy.allowedMetrics().contains(decision.metric())) {
                return new Notice("UNSUPPORTED", "当前能力登记不允许查询指标「" + decision.metric() + "」。", List.of());
            }
            if (!capPolicy.allowedFields().isEmpty()) {
                if ((filters.flowId() != null && !capPolicy.allowedFields().contains("flowId"))
                        || (filters.stageId() != null && !capPolicy.allowedFields().contains("stageId"))
                        || (filters.dateField() != null && !capPolicy.allowedFields().contains("dateField"))
                        || (filters.period() != null && !capPolicy.allowedFields().contains("period"))
                        || (filters.selectedTicketIds() != null && !capPolicy.allowedFields().contains("selectedTicketIds"))
                        || (decision.status() != null && !capPolicy.allowedFields().contains("status"))
                        || (decision.limit() != null && !capPolicy.allowedFields().contains("limit"))) {
                    return new Notice("UNSUPPORTED", "查询请求使用了未在当前能力登记表中开放的筛选字段。", List.of());
                }
            }
        }

        // 1. 校验 metric 与 scope 依据真实性及值一致性
        if (!verifyMetricOrScopeOrigin(ctx, snap, sentRefs, "metric", decision.metric(), basis.metric())
                || !verifyMetricOrScopeOrigin(ctx, snap, sentRefs, "scope", decision.scope(), basis.scope())) {
            return clarify(ctx, snap, "METRIC", "请明确你想查询的是数量统计还是具体工单列表，以及查询范围。");
        }

        // 2. 校验 filters/status 与 basis 一一对应及来源值一致（防止 PAGE 选 P05 却篡改查 P02）
        if (!verifyFilterBasisSync(ctx, snap, sentRefs, filters, decision.status(), basis, authorizedFlows)) {
            return clarify(ctx, snap, "OBJECT", "查询条件与页面、焦点或已授权来源不一致，请确认流程、时间范围与工单状态。");
        }

        List<String> usedSourceRefs = new ArrayList<>();
        List<MemoryUsageRef> citedMemories = new ArrayList<>();

        // 3. 校验 aliasRef 与 filters.flowId 一致性（N08）
        if (decision.aliasRef() != null) {
            if (filters.flowId() == null || basis.flowId() == null
                    || !"REF".equals(basis.flowId().from())
                    || !decision.aliasRef().equals(basis.flowId().ref())) {
                return clarify(ctx, snap, "FLOW", "简称引用与查询流程条件不一致，请确认要查询哪个流程。");
            }
            AuthorizedSource src = resolveVerifiedRef(snap, sentRefs, decision.aliasRef());
            if (src == null || !"ALIAS".equals(src.kind()) || src.memoryRecord() == null) {
                return clarify(ctx, snap, "FLOW", "简称来源未在本轮发送或已失效，请确认需要查询的流程。");
            }
            if (!filters.flowId().equals(src.memoryRecord().targetFlowId())) {
                return clarify(ctx, snap, "FLOW", "简称映射的目标流程与当前查询流程冲突，请确认需要查询的流程。");
            }
            usedSourceRefs.add(src.ref());
            citedMemories.add(new MemoryUsageRef(src.memoryRecord().itemId(), src.memoryRecord().version(), "CITED"));
        } else if (basis.flowId() != null && "REF".equals(basis.flowId().from())) {
            AuthorizedSource src = resolveVerifiedRef(snap, sentRefs, basis.flowId().ref());
            if (src == null) {
                return clarify(ctx, snap, "FLOW", "引用的流程或简称来源无效，请明确需要查询的流程。");
            }
            usedSourceRefs.add(src.ref());
            if (src.memoryRecord() != null) {
                citedMemories.add(new MemoryUsageRef(src.memoryRecord().itemId(), src.memoryRecord().version(), "CITED"));
            }
        }

        // 4. 校验流程目录支持性及日期字段能力
        String flowId = filters.flowId();
        if (flowId != null) {
            FlowCatalogEntry flowEntry = authorizedFlows.stream()
                    .filter(f -> f.flowId().equals(flowId))
                    .findFirst()
                    .orElse(null);
            if (flowEntry == null) {
                return new Notice("UNSUPPORTED", "所选流程不存在或不在当前可见范围内。", List.of());
            }
            if (filters.stageId() != null && !flowEntry.stages().contains(filters.stageId())) {
                return clarify(ctx, snap, "OBJECT", "该流程下未找到环节「" + filters.stageId() + "」，请确认环节名称。");
            }
            if (filters.period() != null && !"ALL".equals(filters.period())) {
                String df = filters.dateField() != null ? filters.dateField() : "CREATED_AT";
                if (!flowEntry.supportedDateFields().contains(df)) {
                    return new Notice("UNSUPPORTED", "当前数据源不支持按该时间字段（" + df + "）筛选。", List.of());
                }
            }
        }

        // 5. 校验范围 DISPLAYED_IDS vs FILTER_SET 与追问澄清规则
        List<String> targetTicketIds = null;
        String scope = decision.scope();
        if ("DISPLAYED_IDS".equals(scope)) {
            if (!ctx.capabilities().contains(CapabilityKinds.TICKETS_LIST)) {
                return clarify(ctx, snap, "OBJECT", "当前账户未开放工单明细查看能力，已展示的工单范围不可用，请明确流程或统计条件。");
            }
            if (filters.selectedTicketIds() != null && !filters.selectedTicketIds().isEmpty()) {
                targetTicketIds = filters.selectedTicketIds();
            } else if (ctx.page() != null && ctx.page().selectedTicketIds() != null && !ctx.page().selectedTicketIds().isEmpty()) {
                targetTicketIds = ctx.page().selectedTicketIds();
            } else if (!snap.workingState().focusTicketIds().isEmpty()) {
                targetTicketIds = snap.workingState().focusTicketIds();
            } else {
                return clarify(ctx, snap, "OBJECT", "当前没有可参考的已展示工单，请说明具体单号或流程。");
            }
        } else {
            // FILTER_SET: 检查指代词且上轮存在局部展示差异时的澄清规则
            WorkingStateV2 ws = snap.workingState();
            if (!ws.focusTicketIds().isEmpty()
                    && ws.lastTotal() != null
                    && ws.lastTotal() > ws.focusTicketIds().size()
                    && containsAny(ctx.message(), REFERENTIAL_HINTS)
                    && !containsAny(ctx.message(), EXPLICIT_ALL_HINTS)
                    && !containsAny(ctx.message(), EXPLICIT_PAGE_HINTS)) {
                return clarifyWithValues(
                        ctx, snap, "SCOPE",
                        "只查刚才显示的 " + ws.focusTicketIds().size() + " 条，还是刚才符合条件的全部 " + ws.lastTotal() + " 条？",
                        flowId, filters.stageId(), filters.dateField(), filters.period(),
                        decision.status(), decision.metric(), decision.limit(), ws.focusTicketIds()
                );
            }
            if (filters.selectedTicketIds() != null && !filters.selectedTicketIds().isEmpty()) {
                boolean fromPageOrFocus = basis.selectedTicketIds() != null
                        && ("PAGE".equals(basis.selectedTicketIds().from()) || "FOCUS".equals(basis.selectedTicketIds().from()));
                if (fromPageOrFocus || containsAny(ctx.message(), EXPLICIT_ALL_HINTS)) {
                    return clarifyWithValues(
                            ctx, snap, "SCOPE",
                            "请确认是只统计刚才展示的那 " + filters.selectedTicketIds().size() + " 条工单，还是查询当前流程全部符合条件的工单？",
                            flowId, filters.stageId(), filters.dateField(), filters.period(),
                            decision.status(), decision.metric(), decision.limit(), filters.selectedTicketIds()
                    );
                }
            }
            if (flowId == null && (filters.selectedTicketIds() == null || filters.selectedTicketIds().isEmpty())) {
                return clarify(ctx, snap, "FLOW", "请先说明要查询哪个业务流程的工单。");
            }
            targetTicketIds = filters.selectedTicketIds();
        }

        // 6. 裁决展示条数 limit（优先本轮明确要求 > 流程偏好 > 全局偏好 > 20；COUNT 禁止 limit）
        String limitExcerpt = basis.limit() != null ? basis.limit().excerpt() : null;
        LimitDecision limitDecision = intentGuard.resolveLimit(
                decision.metric(), decision.limit(), limitExcerpt, ctx.message(),
                snap.flowPreferenceRecord(), snap.globalPreferenceRecord()
        );
        if (!limitDecision.valid()) {
            return clarify(ctx, snap, "LIMIT", limitDecision.errorReason());
        }

        List<MemoryUsageRef> appliedMemories = new ArrayList<>();
        if (limitDecision.appliedRecord() != null) {
            MemoryRecord rec = limitDecision.appliedRecord();
            appliedMemories.add(new MemoryUsageRef(rec.itemId(), rec.version(), "APPLIED"));
        }

        // 7. 独立裁决附带的长期变更 mutation（误提案仅抑制并提示，不阻断合法的当轮查询）
        MutationDraft proposalDraft = null;
        String suppressedNote = null;
        if (decision.mutation() != null) {
            if ("NORMAL".equals(ctx.mode()) && !ctx.capabilities().contains(CapabilityKinds.MEMORY_PROPOSE)) {
                suppressedNote = "当前账户未开放长期记忆提案能力，本次仅执行查询，未生成待确认提案。";
            } else {
                MutationCheckResult mutCheck = intentGuard.evaluateMutation(
                        ctx.mode(), decision.mutation(), ctx.message(), authorizedFlows, existingProposalSlot
                );
                if (mutCheck.accepted()) {
                    proposalDraft = mutCheck.draft();
                } else if (mutCheck.noticeReason() != null) {
                    suppressedNote = mutCheck.noticeReason();
                }
            }
        }

        String filterDisplay = buildFilterDisplay(flowId, authorizedFlows, filters.stageId(), filters.dateField(), filters.period(), decision.status(), scope, targetTicketIds);
        TicketQueryCriteria criteria = new TicketQueryCriteria(
                ctx.tenantId(),
                ctx.userId(),
                ctx.allowedDepts(),
                ctx.zoneId(),
                flowId,
                filters.stageId(),
                decision.status(),
                filters.dateField(),
                filters.period(),
                targetTicketIds,
                limitDecision.limit(),
                decision.metric(),
                ctx.clock()
        );

        return new ExecuteQuery(
                criteria, scope, filterDisplay, limitDecision.limit(), limitDecision.originLabel(),
                proposalDraft, suppressedNote, usedSourceRefs, appliedMemories, citedMemories
        );
    }

    private Resolution resolveUseSource(
            TurnContext ctx,
            RecallSnapshot snap,
            ActionDto decision,
            Set<String> sentRefs,
            Map<String, CapabilityPolicy> policies) {
        AuthorizedSource src = resolveVerifiedRef(snap, sentRefs, decision.ref());
        if (src == null) {
            return new Notice("NO_RECORD", "没有找到可核验的已授权记录。", List.of());
        }
        if (!isCompatibleSourceField(src.kind(), decision.field())) {
            return new Notice("UNSUPPORTED", "来源类型「" + src.kind() + "」与声明字段「" + decision.field() + "」不匹配。", List.of());
        }
        String requiredCap = readCapabilityForSourceKind(src.kind());
        if (requiredCap != null && !ctx.capabilities().contains(requiredCap)) {
            return new Notice("UNSUPPORTED", "当前会话或账户不具备读取来源类型「" + src.kind() + "」的能力。", List.of());
        }
        if (requiredCap != null && policies != null) {
            CapabilityPolicy policy = policies.get(requiredCap);
            if (policy == null || (!policy.allowedMetrics().isEmpty() && !policy.allowedMetrics().contains(decision.field()))) {
                return new Notice("UNSUPPORTED", "当前能力策略不允许读取来源字段「" + decision.field() + "」。", List.of());
            }
        }
        String asOf = OffsetDateTime.now(ctx.clock().withZone(ZoneOffset.UTC)).toString();
        String sourceKind = switch (src.kind()) {
            case "FLOW" -> "FLOW";
            case "MESSAGE" -> "MESSAGE";
            case "RECEIPT" -> "RECEIPT";
            default -> "MEMORY";
        };
        ProofDto proof = new ProofDto(src.ref(), sourceKind, decision.field(), src.version(), asOf);
        List<MemoryUsageRef> cited = src.memoryRecord() == null
                ? List.of()
                : List.of(new MemoryUsageRef(src.memoryRecord().itemId(), src.memoryRecord().version(), "CITED"));
        String text = "已核对来源（" + src.kind() + " v" + src.version() + "）：" + src.content();
        return new CiteSources(List.of(proof), text, List.of(src.ref()), cited);
    }

    private static String readCapabilityForSourceKind(String kind) {
        if (kind == null) return null;
        return switch (kind) {
            case "FLOW" -> "flow.read";
            case "PREFERENCE" -> "memory.preference.read";
            case "ALIAS" -> "memory.alias.read";
            case "EXPERIENCE" -> "memory.experience.read";
            case "ARCHIVE" -> "memory.archive.read";
            default -> null;
        };
    }

    private Resolution resolveStandalonePropose(
            TurnContext ctx,
            RecallSnapshot snap,
            ActionDto decision,
            List<FlowCatalogEntry> authorizedFlows,
            MemoryRecord existingProposalSlot) {
        if (!"NORMAL".equals(ctx.mode()) || !ctx.capabilities().contains("memory.propose")) {
            return new Notice("UNSUPPORTED", "当前对话模式不允许生成长期记忆提案。", List.of());
        }
        MutationCheckResult mutCheck = intentGuard.evaluateMutation(
                ctx.mode(), decision.mutation(), ctx.message(), authorizedFlows, existingProposalSlot
        );
        if (mutCheck.alreadyEffective()) {
            return new Notice("NO_RECORD", mutCheck.noticeReason(), List.of());
        }
        if (!mutCheck.accepted()) {
            if (mutCheck.clarifyMissing() != null) {
                return clarify(ctx, snap, mutCheck.clarifyMissing(), mutCheck.noticeReason());
            }
            return new Notice("UNSUPPORTED", mutCheck.noticeReason() != null ? mutCheck.noticeReason() : "无法创建该长期记忆提案。", List.of());
        }
        MutationDraft draft = mutCheck.draft();
        String actionLabel = switch (draft.operation()) {
            case "CREATE" -> "新增";
            case "REPLACE" -> "修改";
            case "REVOKE" -> "撤销";
            default -> draft.operation();
        };
        String valuePart = draft.newValue() != null ? "为「" + draft.newValue() + "」" : "";
        String text = "已生成待确认提案：" + actionLabel + " [" + draft.scope() + "] " + draft.key() + valuePart + "。确认保存前尚未生效。";
        return new CreateProposal(draft, text, List.of());
    }

    private Resolution resolveClarifyAction(TurnContext ctx, RecallSnapshot snap, String missing) {
        String safeMissing = (missing == null || missing.isBlank()) ? "TASK" : missing;
        String question = switch (safeMissing) {
            case "FLOW" -> "你想查询或设置哪一个业务流程？";
            case "SCOPE" -> {
                WorkingStateV2 ws = snap.workingState();
                if (!ws.focusTicketIds().isEmpty() && ws.lastTotal() != null) {
                    yield "只查刚才显示的 " + ws.focusTicketIds().size() + " 条，还是刚才符合条件的全部 " + ws.lastTotal() + " 条？";
                }
                yield "请问你是指刚才展示的那几条工单，还是符合条件的所有工单？";
            }
            case "STATUS" -> "你想查看所有未办结工单，还是已经超期的？";
            case "DATE" -> "请确认需要按哪个时间字段和周期范围查询（如本月创建或全部时间）？";
            case "METRIC" -> "你想查看工单总数统计，还是具体工单明细列表？";
            case "LIMIT" -> "请说明希望本次或长期每次默认展示多少条（1 至 50）？";
            case "MEMORY_SCOPE" -> "这项设置希望仅适用当前流程，还是适用所有流程（全局）？";
            case "MEMORY_VALUE" -> "请说明希望保存的具体数值或业务含义。";
            case "MULTIPLE_INTENTS" -> "检测到多个独立问题，请先选择优先处理哪一项。";
            case "OBJECT" -> "请说明具体要查询哪张工单或哪一个业务对象？";
            default -> "当前信息尚不完整，请补充具体流程、对象或查询要求。";
        };
        return clarify(ctx, snap, safeMissing, question);
    }

    private Resolution resolveNoticeAction(TurnContext ctx, RecallSnapshot snap, ActionDto decision, int remainingReadActions) {
        String reason = decision.reason() != null ? decision.reason() : "UNSUPPORTED";
        if ("NO_RECORD".equals(reason) && !"PRIVATE".equals(ctx.mode())) {
            // 无触发词保障：模型准备答 NO_RECORD 时，若本轮未按需检索个人别名且仍有预算，先强制补查一次
            if (snap.lookupCount("ALIAS") == 0 && remainingReadActions > 0 && ctx.capabilities().contains("memory.alias.read")) {
                return new ContinueLookup("LOOKUP_MEMORY", "ALIAS", ctx.message().trim(), ctx.message().trim(), null, null, null);
            }
            return new Notice("NO_RECORD", "我在可检索范围内没有找到相关的已确认记录。你可以直接说明含义或提供线索。", List.of());
        }
        if ("SOCIAL".equals(reason)) {
            return new Notice("SOCIAL", "你好，请直接告诉我你想查询的流程、工单范围或需要调整的个人偏好。", List.of());
        }
        if ("NO_RECORD".equals(reason)) {
            return new Notice("NO_RECORD", "当前没有找到对应的已确认记录或授权来源。", List.of());
        }
        return new Notice("UNSUPPORTED", "该请求超出当前已接入数据源或权限核验范围，无法给出未经核实的事实结论。", List.of());
    }

    private Clarify clarify(TurnContext ctx, RecallSnapshot snap, String missing, String baseQuestion) {
        PageDto p = ctx.page();
        return clarifyWithValues(
                ctx, snap, missing, baseQuestion,
                p != null ? p.flowId() : null,
                p != null ? p.stageId() : null,
                p != null ? p.dateField() : null,
                p != null ? p.period() : null,
                null, null, null,
                snap.workingState().focusTicketIds()
        );
    }

    private Clarify clarifyWithValues(
            TurnContext ctx,
            RecallSnapshot snap,
            String missing,
            String baseQuestion,
            String flowId,
            String stageId,
            String dateField,
            String period,
            String status,
            String metric,
            Integer explicitLimit,
            List<String> candidateTicketIds) {
        PendingStateV2 prev = snap.workingState().pending();
        int count = (prev != null && missing.equals(prev.missing())) ? prev.clarifyCount() + 1 : 1;
        String question = baseQuestion;
        if (count >= 3) {
            question = baseQuestion + "（已连续追问同一字段，请在页面上方筛选栏直接选择范围后重新提交）";
        }
        String expiresAt = OffsetDateTime.now(ctx.clock().withZone(ZoneOffset.UTC)).plusMinutes(10).toString();
        PendingStateV2 nextPending = "PRIVATE".equals(ctx.mode())
                ? null
                : new PendingStateV2(
                        missing, question, flowId, stageId, dateField, period,
                        status, metric, explicitLimit, candidateTicketIds, count, expiresAt
                );
        return new Clarify(missing, question, nextPending, question);
    }

    private boolean verifyFilterBasisSync(
            TurnContext ctx, RecallSnapshot snap, Set<String> sentRefs,
            PageDto filters, String status, QueryBasisDto basis,
            List<FlowCatalogEntry> authorizedFlows) {
        if ((filters.flowId() != null) != (basis.flowId() != null)) return false;
        if ((filters.stageId() != null) != (basis.stageId() != null)) return false;
        if ((filters.dateField() != null) != (basis.dateField() != null)) return false;
        if ((filters.period() != null) != (basis.period() != null)) return false;
        if ((filters.selectedTicketIds() != null) != (basis.selectedTicketIds() != null)) return false;
        if ((status != null) != (basis.status() != null)) return false;

        return verifyFilterValueOrigin(ctx, snap, sentRefs, "flowId", filters.flowId(), basis.flowId(), authorizedFlows)
                && verifyFilterValueOrigin(ctx, snap, sentRefs, "stageId", filters.stageId(), basis.stageId(), authorizedFlows)
                && verifyFilterValueOrigin(ctx, snap, sentRefs, "dateField", filters.dateField(), basis.dateField(), authorizedFlows)
                && verifyFilterValueOrigin(ctx, snap, sentRefs, "period", filters.period(), basis.period(), authorizedFlows)
                && verifyFilterValueOrigin(ctx, snap, sentRefs, "selectedTicketIds", filters.selectedTicketIds(), basis.selectedTicketIds(), authorizedFlows)
                && verifyFilterValueOrigin(ctx, snap, sentRefs, "status", status, basis.status(), authorizedFlows);
    }

    private boolean verifyMetricOrScopeOrigin(
            TurnContext ctx, RecallSnapshot snap, Set<String> sentRefs,
            String kind, String value, QueryOriginDto origin) {
        if (origin == null) {
            return false;
        }
        return switch (origin.from()) {
            case "USER" -> MemoryKeyNormalizer.containsExcerpt(ctx.message(), origin.excerpt());
            case "PAGE" -> {
                if (ctx.page() == null) yield false;
                if ("scope".equals(kind) && "DISPLAYED_IDS".equals(value)) {
                    yield ctx.capabilities().contains(CapabilityKinds.TICKETS_LIST)
                            && ctx.page().selectedTicketIds() != null && !ctx.page().selectedTicketIds().isEmpty();
                }
                yield true;
            }
            case "FOCUS" -> !snap.workingState().focusTicketIds().isEmpty() || snap.workingState().pending() != null;
            case "REF" -> resolveVerifiedRef(snap, sentRefs, origin.ref()) != null;
            default -> false;
        };
    }

    private boolean verifyFilterValueOrigin(
            TurnContext ctx, RecallSnapshot snap, Set<String> sentRefs,
            String fieldName, Object actualValue, QueryOriginDto origin,
            List<FlowCatalogEntry> authorizedFlows) {
        if (origin == null) {
            return actualValue == null;
        }
        if (actualValue == null) {
            return false;
        }
        return switch (origin.from()) {
            case "USER" -> {
                if (!MemoryKeyNormalizer.containsExcerpt(ctx.message(), origin.excerpt())) {
                    yield false;
                }
                if ("flowId".equals(fieldName) && actualValue instanceof String fid) {
                    yield verifyFlowMatchesExcerptOrCatalog(fid, origin.excerpt(), authorizedFlows);
                }
                yield true;
            }
            case "PAGE" -> verifyPageFieldValue(ctx.page(), fieldName, actualValue, ctx.capabilities().contains(CapabilityKinds.TICKETS_LIST));
            case "FOCUS" -> verifyFocusFieldValue(snap, fieldName, actualValue);
            case "REF" -> verifyRefFieldValue(snap, sentRefs, fieldName, actualValue, origin.ref());
            default -> false;
        };
    }

    private static boolean verifyPageFieldValue(PageDto page, String fieldName, Object actualValue, boolean allowTicketIds) {
        if (page == null) {
            return false;
        }
        return switch (fieldName) {
            case "flowId" -> Objects.equals(actualValue, page.flowId());
            case "stageId" -> Objects.equals(actualValue, page.stageId());
            case "dateField" -> Objects.equals(actualValue, page.dateField());
            case "period" -> Objects.equals(actualValue, page.period());
            case "selectedTicketIds" -> allowTicketIds
                    && page.selectedTicketIds() != null
                    && actualValue instanceof List<?> list
                    && !list.isEmpty()
                    && page.selectedTicketIds().containsAll(list);
            // PageDto 无 status 字段，不得把 status 伪装成来自 PAGE
            case "status" -> false;
            default -> false;
        };
    }

    private static boolean verifyFocusFieldValue(RecallSnapshot snap, String fieldName, Object actualValue) {
        WorkingStateV2 ws = snap.workingState();
        if ("selectedTicketIds".equals(fieldName)) {
            if (!(actualValue instanceof List<?> ids) || ids.isEmpty()) {
                return false;
            }
            if (!ws.focusTicketIds().isEmpty() && ws.focusTicketIds().containsAll(ids)) {
                return true;
            }
            return ws.pending() != null && ws.pending().candidateTicketIds() != null
                    && ws.pending().candidateTicketIds().containsAll(ids);
        }
        Object prevVal = ws.activeFilters() != null ? ws.activeFilters().get(fieldName) : null;
        if (prevVal != null && Objects.equals(String.valueOf(prevVal), String.valueOf(actualValue))) {
            return true;
        }
        if (ws.pending() != null) {
            String pendingVal = switch (fieldName) {
                case "flowId" -> ws.pending().flowId();
                case "stageId" -> ws.pending().stageId();
                case "dateField" -> ws.pending().dateField();
                case "period" -> ws.pending().period();
                case "status" -> ws.pending().status();
                default -> null;
            };
            return Objects.equals(pendingVal, String.valueOf(actualValue));
        }
        return false;
    }

    private boolean verifyRefFieldValue(RecallSnapshot snap, Set<String> sentRefs, String fieldName, Object actualValue, String ref) {
        AuthorizedSource src = resolveVerifiedRef(snap, sentRefs, ref);
        if (src == null) {
            return false;
        }
        return switch (fieldName) {
            case "flowId" -> {
                if ("ALIAS".equals(src.kind()) && src.memoryRecord() != null) {
                    yield Objects.equals(actualValue, src.memoryRecord().targetFlowId());
                }
                if ("FLOW".equals(src.kind()) && src.flowEntry() != null) {
                    yield Objects.equals(actualValue, src.flowEntry().flowId());
                }
                yield false;
            }
            case "stageId" -> {
                if ("ALIAS".equals(src.kind()) && src.memoryRecord() != null && src.memoryRecord().targetStageId() != null) {
                    yield Objects.equals(actualValue, src.memoryRecord().targetStageId());
                }
                yield "FLOW".equals(src.kind()) && src.flowEntry() != null && src.flowEntry().stages().contains(String.valueOf(actualValue));
            }
            default -> false;
        };
    }

    private static boolean verifyFlowMatchesExcerptOrCatalog(String flowId, String excerpt, List<FlowCatalogEntry> authorizedFlows) {
        if (excerpt == null || excerpt.isBlank()) {
            return false;
        }
        String normEx = MemoryKeyNormalizer.normalizeForExcerpt(excerpt);
        if (normEx.contains(MemoryKeyNormalizer.normalizeForExcerpt(flowId))) {
            return true;
        }
        return authorizedFlows.stream()
                .filter(f -> f.flowId().equals(flowId))
                .anyMatch(f -> normEx.contains(MemoryKeyNormalizer.normalizeForExcerpt(f.flowName()))
                        || f.stages().stream().anyMatch(st -> normEx.contains(MemoryKeyNormalizer.normalizeForExcerpt(st))));
    }

    private static boolean isCompatibleSourceField(String sourceKind, String field) {
        if (sourceKind == null || field == null) {
            return false;
        }
        return switch (sourceKind) {
            case "FLOW" -> "FLOW_RULE".equals(field) || "FLOW_STAGES".equals(field);
            case "PREFERENCE" -> "PREFERENCE".equals(field);
            case "ALIAS" -> "ALIAS".equals(field);
            case "EXPERIENCE" -> "EXPERIENCE_QUOTE".equals(field);
            case "MESSAGE", "ARCHIVE" -> "MESSAGE_QUOTE".equals(field);
            case "RECEIPT" -> "RECEIPT_STATE".equals(field);
            default -> false;
        };
    }

    private AuthorizedSource resolveVerifiedRef(RecallSnapshot snap, Set<String> sentRefs, String ref) {
        if (ref == null || ref.isBlank() || !sentRefs.contains(ref)) {
            return null;
        }
        return snap.allowedSourcesByRef().get(ref);
    }

    private String buildFilterDisplay(
            String flowId, List<FlowCatalogEntry> flows, String stageId,
            String dateField, String period, String status, String scope, List<String> ticketIds) {
        List<String> parts = new ArrayList<>();
        if (flowId != null) {
            String flowName = flows.stream()
                    .filter(f -> f.flowId().equals(flowId))
                    .map(FlowCatalogEntry::flowName)
                    .findFirst()
                    .orElse(flowId);
            parts.add(flowName + "(" + flowId + ")");
        }
        if (stageId != null) {
            parts.add("环节:" + stageId);
        }
        if (period != null && !"ALL".equals(period)) {
            String pLabel = "CURRENT_MONTH".equals(period) ? "本月" : ("CURRENT_QUARTER".equals(period) ? "本季度" : period);
            String dLabel = switch (dateField == null ? "CREATED_AT" : dateField) {
                case "DUE_AT" -> "到期日";
                case "CLOSED_AT" -> "办结日";
                default -> "创建时间";
            };
            parts.add(pLabel + "(" + dLabel + ")");
        } else {
            parts.add("全部时间");
        }
        if (status != null) {
            parts.add("状态:" + status);
        }
        if ("DISPLAYED_IDS".equals(scope) && ticketIds != null) {
            parts.add("指定对象(" + ticketIds.size() + "条)");
        } else {
            parts.add("当前授权可见范围");
        }
        return String.join("，", parts);
    }

    private static boolean containsAny(String msg, List<String> keywords) {
        if (msg == null) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        return keywords.stream().anyMatch(lower::contains);
    }
}
