package com.ebpm.memory.v2.engine;

import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.gateway.TicketGateway;
import com.ebpm.memory.v2.gateway.TicketGateway.FlowCatalogEntry;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.CapabilityRegistry;
import com.ebpm.memory.v2.service.CapabilityRegistry.CapabilityPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 记忆管理引擎主门面：
 * prepare -> lookup -> resolve -> finish（决策生命周期 decide 在 M2 事务 C 补全）。
 */
@Service
public class MemoryEngine {

    private final MemoryReader memoryReader;
    private final MemoryResolver memoryResolver;
    private final FocusReducer focusReducer;
    private final ResultRenderer resultRenderer;
    private final TicketGateway ticketGateway;
    private final CipherService cipherService;
    private final ObjectMapper objectMapper;
    private final CapabilityRegistry capabilityRegistry;

    public MemoryEngine(
            MemoryReader memoryReader,
            MemoryResolver memoryResolver,
            FocusReducer focusReducer,
            ResultRenderer resultRenderer,
            TicketGateway ticketGateway,
            CipherService cipherService,
            ObjectMapper objectMapper) {
        this(memoryReader, memoryResolver, focusReducer, resultRenderer, ticketGateway, cipherService, objectMapper, null);
    }

    @Autowired
    public MemoryEngine(
            MemoryReader memoryReader,
            MemoryResolver memoryResolver,
            FocusReducer focusReducer,
            ResultRenderer resultRenderer,
            TicketGateway ticketGateway,
            CipherService cipherService,
            ObjectMapper objectMapper,
            CapabilityRegistry capabilityRegistry) {
        this.memoryReader = memoryReader;
        this.memoryResolver = memoryResolver;
        this.focusReducer = focusReducer;
        this.resultRenderer = resultRenderer;
        this.ticketGateway = ticketGateway;
        this.cipherService = cipherService;
        this.objectMapper = objectMapper;
        this.capabilityRegistry = capabilityRegistry;
    }

    public RecallSnapshot prepare(
            TurnContext ctx,
            String summary,
            List<HistoryMessageDto> recent,
            WorkingStateV2 rawWorkingState) {
        return prepare(ctx, summary, recent, rawWorkingState, Map.of());
    }

    public RecallSnapshot prepare(
            TurnContext ctx,
            String summary,
            List<HistoryMessageDto> recent,
            WorkingStateV2 rawWorkingState,
            Map<Integer, UUID> assistantSeqToTurnId) {
        if ("PRIVATE".equals(ctx.mode())) {
            RecallSnapshot snap = new RecallSnapshot("", List.of(), WorkingStateV2.empty(), null, null, null, null);
            if (ctx.capabilities().contains("flow.read")) {
                registerPageFlowSource(ctx, snap);
            }
            return snap;
        }

        WorkingStateV2 ws = sanitizeWorkingState(ctx, rawWorkingState);
        String pageFlowId = ctx.page() != null ? ctx.page().flowId() : null;
        if (pageFlowId == null && ws.activeFilters().get("flowId") instanceof String s) {
            pageFlowId = s;
        }

        List<MemoryRecord> prefs = ctx.capabilities().contains("memory.preference.read")
                ? memoryReader.loadActivePreferences(ctx.tenantId(), ctx.userId(), pageFlowId)
                : List.of();
        MemoryRecord flowLimitPref = findLimitPref(prefs, "FLOW", pageFlowId);
        MemoryRecord globalLimitPref = findLimitPref(prefs, "GLOBAL", "GLOBAL");

        RecallSnapshot snap = new RecallSnapshot(
                summary,
                recent,
                ws,
                assistantSeqToTurnId,
                MemoryReader.parsePreferenceLimit(flowLimitPref),
                flowLimitPref,
                MemoryReader.parsePreferenceLimit(globalLimitPref),
                globalLimitPref
        );

        if (ctx.capabilities().contains("flow.read")) {
            registerPageFlowSource(ctx, snap);
        }

        for (MemoryRecord pref : prefs) {
            String ref = snap.nextRef("p");
            String content = "[" + pref.scopeKind() + ":" + pref.scopeId() + "] " + pref.displayKey() + " = " + pref.typedValue();
            snap.registerSource(new AuthorizedSource(ref, "PREFERENCE", pref.version(), content, pref, null), true);
            snap.recordUsage(pref.itemId(), pref.version(), "RETRIEVED");
        }

        if (ctx.capabilities().contains("memory.alias.read")) {
            List<MemoryRecord> matchedAliases = memoryReader.findMatchingAliasesInText(ctx.tenantId(), ctx.userId(), ctx.message());
            List<FlowCatalogEntry> flows = ticketGateway.findFlows(ctx.tenantId(), null, null);
            for (MemoryRecord alias : matchedAliases) {
                if (isAliasAuthorized(alias, flows)) {
                    String ref = snap.nextRef("a");
                    String content = alias.displayKey() + " 对应流程 " + alias.targetFlowId()
                            + (alias.targetStageId() != null ? ("（环节 " + alias.targetStageId() + "）") : "");
                    snap.registerSource(new AuthorizedSource(ref, "ALIAS", alias.version(), content, alias, null), true);
                    snap.recordUsage(alias.itemId(), alias.version(), "RETRIEVED");
                }
            }
        }
        return snap;
    }

    public ObservationDto lookup(TurnContext ctx, RecallSnapshot snap, int stepIndex, ContinueLookup req) {
        if ("GET_FLOW".equals(req.actionType())) {
            if (!ctx.capabilities().contains("flow.read")) {
                ObservationDto obs = new ObservationDto(stepIndex, "GET_FLOW", List.of(), "EMPTY");
                snap.addObservation(obs);
                return obs;
            }
            List<FlowCatalogEntry> found = ticketGateway.findFlows(ctx.tenantId(), req.flowId(), req.flowName());
            List<SourceDto> items = new ArrayList<>();
            for (FlowCatalogEntry f : found.stream().limit(5).toList()) {
                String ref = snap.nextRef("f");
                String content = "流程 " + f.flowId() + "（" + f.flowName() + "），环节="
                        + String.join("/", f.stages()) + "，规则=" + f.overdueRule();
                AuthorizedSource authSrc = new AuthorizedSource(ref, "FLOW", 1, content, null, f);
                snap.registerSource(authSrc, false);
                items.add(new SourceDto(ref, "FLOW", 1, content));
            }
            String match = items.isEmpty() ? "EMPTY" : (items.size() == 1 ? "EXACT" : "CANDIDATES");
            ObservationDto obs = new ObservationDto(stepIndex, "GET_FLOW", items, match);
            snap.addObservation(obs);
            return obs;
        }

        // LOOKUP_MEMORY
        String kind = req.lookupKind();
        String requiredCap = readCapabilityForKind(kind);
        if (requiredCap == null || !ctx.capabilities().contains(requiredCap)) {
            ObservationDto obs = new ObservationDto(stepIndex, "LOOKUP_MEMORY", List.of(), "EMPTY");
            snap.addObservation(obs);
            return obs;
        }
        snap.incrementLookup(kind);
        List<SourceDto> items = new ArrayList<>();

        if ("PREFERENCE".equals(kind)) {
            List<MemoryRecord> recs = memoryReader.lookupExactByKey(ctx.tenantId(), ctx.userId(), "PREFERENCE", req.query());
            for (MemoryRecord rec : recs.stream().limit(5).toList()) {
                String ref = snap.nextRef("p");
                String content = "[" + rec.scopeKind() + ":" + rec.scopeId() + "] " + rec.displayKey() + " = " + rec.typedValue();
                snap.registerSource(new AuthorizedSource(ref, "PREFERENCE", rec.version(), content, rec, null), false);
                snap.recordUsage(rec.itemId(), rec.version(), "RETRIEVED");
                items.add(new SourceDto(ref, "PREFERENCE", rec.version(), content));
            }
        } else if ("ALIAS".equals(kind)) {
            List<FlowCatalogEntry> flows = ticketGateway.findFlows(ctx.tenantId(), null, null);
            List<MemoryRecord> recs = memoryReader.lookupExactByKey(ctx.tenantId(), ctx.userId(), "ALIAS", req.query());
            for (MemoryRecord rec : recs.stream().limit(5).toList()) {
                if (isAliasAuthorized(rec, flows)) {
                    String ref = snap.nextRef("a");
                    String content = rec.displayKey() + " 对应流程 " + rec.targetFlowId()
                            + (rec.targetStageId() != null ? ("（环节 " + rec.targetStageId() + "）") : "");
                    snap.registerSource(new AuthorizedSource(ref, "ALIAS", rec.version(), content, rec, null), false);
                    snap.recordUsage(rec.itemId(), rec.version(), "RETRIEVED");
                    items.add(new SourceDto(ref, "ALIAS", rec.version(), content));
                }
            }
        } else if ("EXPERIENCE".equals(kind)) {
            List<String> terms = combineTerms(req.query(), req.alternatives());
            for (MemoryRecord rec : memoryReader.searchExperiences(ctx.tenantId(), ctx.userId(), terms)) {
                String ref = snap.nextRef("e");
                String content = rec.displayKey() + "：" + rec.typedValue();
                snap.registerSource(new AuthorizedSource(ref, "EXPERIENCE", rec.version(), content, rec, null), false);
                snap.recordUsage(rec.itemId(), rec.version(), "RETRIEVED");
                items.add(new SourceDto(ref, "EXPERIENCE", rec.version(), content));
            }
        } else if ("ARCHIVE".equals(kind)) {
            List<String> terms = combineTerms(req.query(), req.alternatives());
            for (MemoryReader.ArchiveSummaryHit hit : memoryReader.searchReadyArchives(ctx.tenantId(), ctx.userId(), terms)) {
                String ref = snap.nextRef("h");
                String content = "历史会话「" + hit.title() + "」摘要：" + hit.summaryText();
                snap.registerSource(new AuthorizedSource(ref, "ARCHIVE", hit.sourceVersion(), content, null, null), false);
                items.add(new SourceDto(ref, "ARCHIVE", hit.sourceVersion(), content));
            }
        }

        String match = items.isEmpty() ? "EMPTY" : (items.size() == 1 ? "EXACT" : "CANDIDATES");
        ObservationDto obs = new ObservationDto(stepIndex, "LOOKUP_MEMORY", items, match);
        snap.addObservation(obs);
        return obs;
    }

    private static String readCapabilityForKind(String kind) {
        if (kind == null) return null;
        return switch (kind) {
            case "PREFERENCE" -> "memory.preference.read";
            case "ALIAS" -> "memory.alias.read";
            case "EXPERIENCE" -> "memory.experience.read";
            case "ARCHIVE" -> "memory.archive.read";
            default -> null;
        };
    }

    public Resolution resolve(TurnContext ctx, RecallSnapshot snap, StepResponseDto stepResp, int remainingReadActions) {
        if (stepResp.sentRefs() != null) {
            for (String ref : stepResp.sentRefs()) {
                AuthorizedSource src = snap.allowedSourcesByRef().get(ref);
                if (src != null && src.memoryRecord() != null) {
                    snap.recordUsage(src.memoryRecord().itemId(), src.memoryRecord().version(), "SENT");
                }
            }
        }

        List<FlowCatalogEntry> authorizedFlows = ticketGateway.findFlows(ctx.tenantId(), null, null);
        MemoryRecord existingProposalSlot = null;
        if ("NORMAL".equals(ctx.mode()) && stepResp.decision() != null && stepResp.decision().mutation() != null) {
            MutationDto mut = stepResp.decision().mutation();
            String scopeKind = "GLOBAL".equalsIgnoreCase(mut.scope()) ? "GLOBAL" : "FLOW";
            String scopeId = "GLOBAL".equals(scopeKind) ? "GLOBAL"
                    : (mut.scope() != null && mut.scope().toUpperCase().startsWith("FLOW:") ? mut.scope().substring(5).trim() : "");
            existingProposalSlot = memoryReader.findSlotForProposal(
                    ctx.tenantId(), ctx.userId(), mut.type(), scopeKind, scopeId,
                    MemoryKeyNormalizer.normalizeKey(mut.key())
            );
        }

        Map<String, CapabilityPolicy> policies = capabilityRegistry == null
                ? null
                : capabilityRegistry.resolvePolicies(
                        new UserContext(ctx.tenantId(), ctx.userId(), ctx.displayName(), ctx.allowedDepts()),
                        ctx.mode()
                );

        return memoryResolver.resolve(ctx, snap, stepResp, authorizedFlows, existingProposalSlot, remainingReadActions, policies);
    }

    public TurnDelta finish(TurnContext ctx, RecallSnapshot snap, Resolution resolution, ExecutionOutcome outcome) {
        WorkingStateV2 nextWs = focusReducer.reduce(snap.workingState(), resolution, outcome);

        UUID proposalId = null;
        if (resolution instanceof ExecuteQuery eq && eq.proposalDraft() != null
                && outcome != null && outcome.queryResult() != null
                && (outcome.queryResult().outcome() == TicketGateway.QueryOutcome.OK
                || outcome.queryResult().outcome() == TicketGateway.QueryOutcome.EMPTY)) {
            proposalId = UUID.randomUUID();
        } else if (resolution instanceof CreateProposal) {
            proposalId = UUID.randomUUID();
        }

        if (resolution instanceof ExecuteQuery eq) {
            eq.appliedMemories().forEach(u -> snap.recordUsage(u.itemId(), u.version(), "APPLIED"));
            eq.citedMemories().forEach(u -> snap.recordUsage(u.itemId(), u.version(), "CITED"));
        } else if (resolution instanceof CiteSources cs) {
            cs.citedMemories().forEach(u -> snap.recordUsage(u.itemId(), u.version(), "CITED"));
        }

        String filterDigest = null;
        String rowsJson = null;
        if (resolution instanceof ExecuteQuery eq && outcome != null && outcome.queryResult() != null) {
            filterDigest = cipherService.sha256Hex(eq.filterDisplay() + "|" + eq.scope());
            rowsJson = objectMapper.writeValueAsString(outcome.queryResult().rows());
        }

        TurnDelta delta = resultRenderer.buildDelta(
                ctx, resolution, outcome, nextWs, proposalId, filterDigest, rowsJson, snap.usageRefs()
        );

        // 记录本轮结果在提交前须仍然启用的能力，供 CommitService 事务内最终复核
        Set<String> required = new LinkedHashSet<>();
        if (delta.sourceRefs() != null) {
            for (String ref : delta.sourceRefs()) {
                AuthorizedSource src = snap.allowedSourcesByRef().get(ref);
                String cap = src == null ? null : CapabilityKinds.forSourceKind(src.kind());
                if (cap != null) {
                    required.add(cap);
                }
            }
        }
        if (resolution instanceof ExecuteQuery eq && delta.evidence() != null) {
            required.add(CapabilityKinds.forTicketMetric(eq.criteria().metric()));
        }
        if (delta.proofs() != null) {
            for (ProofDto proof : delta.proofs()) {
                String cap = CapabilityKinds.forProof(proof.sourceKind(), proof.field());
                if (cap != null) {
                    required.add(cap);
                }
            }
        }
        if (delta.proposal() != null) {
            required.add(CapabilityKinds.MEMORY_PROPOSE);
        }
        return delta.withRequiredCapabilities(required);
    }

    private void registerPageFlowSource(TurnContext ctx, RecallSnapshot snap) {
        if (ctx.page() == null || ctx.page().flowId() == null || ctx.page().flowId().isBlank()) {
            return;
        }
        List<FlowCatalogEntry> found = ticketGateway.findFlows(ctx.tenantId(), ctx.page().flowId(), null);
        for (FlowCatalogEntry f : found) {
            String ref = snap.nextRef("f");
            String content = "流程 " + f.flowId() + "（" + f.flowName() + "），环节="
                    + String.join("/", f.stages()) + "，规则=" + f.overdueRule();
            snap.registerSource(new AuthorizedSource(ref, "FLOW", 1, content, null, f), true);
        }
    }

    private WorkingStateV2 sanitizeWorkingState(TurnContext ctx, WorkingStateV2 ws) {
        if (ws == null) {
            return WorkingStateV2.empty();
        }
        PendingStateV2 pending = ws.pending();
        if (pending != null && pending.expiresAt() != null) {
            try {
                OffsetDateTime exp = OffsetDateTime.parse(pending.expiresAt());
                if (OffsetDateTime.now(ctx.clock().withZone(ZoneOffset.UTC)).isAfter(exp)) {
                    pending = null;
                }
            } catch (Exception ignored) {
                pending = null;
            }
        }
        // 新轮页面显式切换了流程时，清除旧流程残留的焦点和待补任务
        if (ctx.page() != null && ctx.page().flowId() != null && !ctx.page().flowId().isBlank()) {
            Object oldFlow = ws.activeFilters().get("flowId");
            if (oldFlow instanceof String s && !s.equals(ctx.page().flowId())) {
                return new WorkingStateV2(List.of(), java.util.Map.of("flowId", ctx.page().flowId()), null, null, null, null, null, null);
            }
        }
        WorkingStateV2 base = new WorkingStateV2(
                ws.focusTicketIds(), ws.activeFilters(), ws.lastScope(), ws.lastTotal(),
                ws.lastQueryRef(), ws.lastAsOf(), ws.lastRuleVersion(), pending
        );
        return com.ebpm.memory.v2.service.SubjectAccessGuard.applyCapabilityFilter(base, true, ctx.capabilities());
    }

    private static MemoryRecord findLimitPref(List<MemoryRecord> prefs, String scopeKind, String scopeId) {
        if (scopeId == null || scopeId.isBlank()) {
            return null;
        }
        return prefs.stream()
                .filter(p -> scopeKind.equals(p.scopeKind()) && scopeId.equals(p.scopeId())
                        && MemoryReader.PREF_LIMIT_KEY.equals(p.normalizedKey()))
                .findFirst()
                .orElse(null);
    }

    private static boolean isAliasAuthorized(MemoryRecord alias, List<FlowCatalogEntry> flows) {
        if (alias.targetFlowId() == null) return false;
        return flows.stream().anyMatch(f -> f.flowId().equals(alias.targetFlowId())
                && (alias.targetStageId() == null || f.stages().contains(alias.targetStageId())));
    }

    private static List<String> combineTerms(String query, List<String> alternatives) {
        List<String> terms = new ArrayList<>();
        if (query != null && !query.isBlank()) terms.add(query.trim());
        if (alternatives != null) {
            for (String alt : alternatives) {
                if (alt != null && !alt.isBlank()) terms.add(alt.trim());
            }
        }
        return terms;
    }
}
