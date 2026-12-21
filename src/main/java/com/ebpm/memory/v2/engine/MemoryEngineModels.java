package com.ebpm.memory.v2.engine;

import com.ebpm.memory.v2.gateway.TicketGateway.FlowCatalogEntry;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryCriteria;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryResult;
import com.ebpm.memory.v2.model.V2Dtos.*;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * MemoryEngine 内部领域模型与裁决结果定义。
 */
public final class MemoryEngineModels {

    private MemoryEngineModels() {}

    public record TurnContext(
            String tenantId,
            String userId,
            String displayName,
            List<String> allowedDepts,
            ZoneId zoneId,
            long permissionVersion,
            long memoryEpoch,
            UUID sessionId,
            int sessionVersion,
            UUID turnId,
            String mode,
            String intent,
            String message,
            PageDto page,
            List<String> capabilities,
            Clock clock
    ) {
        /** 以当前最新能力重建上下文（调用方负责只收窄不扩权）。 */
        public TurnContext withCapabilities(List<String> nextCapabilities) {
            return new TurnContext(
                    tenantId, userId, displayName, allowedDepts, zoneId, permissionVersion, memoryEpoch,
                    sessionId, sessionVersion, turnId, mode, intent, message, page,
                    nextCapabilities == null ? List.of() : List.copyOf(nextCapabilities), clock
            );
        }
    }

    public record MemoryRecord(
            UUID itemId,
            int version,
            String type,
            String scopeKind,
            String scopeId,
            String normalizedKey,
            String displayKey,
            String typedValue,
            String targetFlowId,
            String targetStageId,
            UUID sourceMessageId,
            OffsetDateTime expiresAt,
            String state
    ) {
        public MemoryRecord(
                UUID itemId,
                int version,
                String type,
                String scopeKind,
                String scopeId,
                String normalizedKey,
                String displayKey,
                String typedValue,
                String targetFlowId,
                String targetStageId,
                UUID sourceMessageId,
                OffsetDateTime expiresAt) {
            this(itemId, version, type, scopeKind, scopeId, normalizedKey, displayKey,
                    typedValue, targetFlowId, targetStageId, sourceMessageId, expiresAt, "ACTIVE");
        }
    }

    public record AuthorizedSource(
            String ref,
            String kind,
            int version,
            String content,
            MemoryRecord memoryRecord,
            FlowCatalogEntry flowEntry
    ) {}

    public record MemoryUsageRef(
            UUID itemId,
            int version,
            String usageKind
    ) {}

    public static final class RecallSnapshot {
        private final String summary;
        private List<HistoryMessageDto> recent;
        private WorkingStateV2 workingState;
        private final Map<Integer, UUID> assistantSeqToTurnId;
        private final Integer flowEffectiveLimit;
        private final MemoryRecord flowPreferenceRecord;
        private final Integer globalEffectiveLimit;
        private final MemoryRecord globalPreferenceRecord;
        private final List<SourceDto> sourcesForModel = new ArrayList<>();
        private final Map<String, AuthorizedSource> allowedSourcesByRef = new LinkedHashMap<>();
        private final List<ObservationDto> observations = new ArrayList<>();
        private final Map<String, Integer> lookupCountsByKind = new HashMap<>();
        private final List<MemoryUsageRef> usageRefs = new ArrayList<>();
        private int refCounter = 0;

        public RecallSnapshot(
                String summary,
                List<HistoryMessageDto> recent,
                WorkingStateV2 workingState,
                Integer flowEffectiveLimit,
                MemoryRecord flowPreferenceRecord,
                Integer globalEffectiveLimit,
                MemoryRecord globalPreferenceRecord) {
            this(summary, recent, workingState, Map.of(), flowEffectiveLimit, flowPreferenceRecord, globalEffectiveLimit, globalPreferenceRecord);
        }

        public RecallSnapshot(
                String summary,
                List<HistoryMessageDto> recent,
                WorkingStateV2 workingState,
                Map<Integer, UUID> assistantSeqToTurnId,
                Integer flowEffectiveLimit,
                MemoryRecord flowPreferenceRecord,
                Integer globalEffectiveLimit,
                MemoryRecord globalPreferenceRecord) {
            this.summary = summary != null ? summary : "";
            this.recent = recent != null ? recent : List.of();
            this.workingState = workingState != null ? workingState : WorkingStateV2.empty();
            this.assistantSeqToTurnId = assistantSeqToTurnId != null ? Map.copyOf(assistantSeqToTurnId) : Map.of();
            this.flowEffectiveLimit = flowEffectiveLimit;
            this.flowPreferenceRecord = flowPreferenceRecord;
            this.globalEffectiveLimit = globalEffectiveLimit;
            this.globalPreferenceRecord = globalPreferenceRecord;
        }

        public String nextRef(String prefix) {
            refCounter++;
            return prefix + refCounter;
        }

        public void registerSource(AuthorizedSource src, boolean sendToModel) {
            allowedSourcesByRef.put(src.ref(), src);
            if (sendToModel) {
                sourcesForModel.add(new SourceDto(src.ref(), src.kind(), src.version(), src.content()));
            }
        }

        public void addObservation(ObservationDto obs) {
            observations.add(obs);
        }

        public void incrementLookup(String kind) {
            lookupCountsByKind.merge(kind, 1, Integer::sum);
        }

        public int lookupCount(String kind) {
            return lookupCountsByKind.getOrDefault(kind, 0);
        }

        public void recordUsage(UUID itemId, int version, String usageKind) {
            if (itemId == null) return;
            MemoryUsageRef ref = new MemoryUsageRef(itemId, version, usageKind);
            if (!usageRefs.contains(ref)) {
                usageRefs.add(ref);
            }
        }

        public String summary() { return summary; }
        public List<HistoryMessageDto> recent() { return recent; }
        public WorkingStateV2 workingState() { return workingState; }
        public Map<Integer, UUID> assistantSeqToTurnId() { return assistantSeqToTurnId; }

        public void refreshContext(List<HistoryMessageDto> nextRecent, WorkingStateV2 nextWorkingState) {
            this.recent = nextRecent != null ? nextRecent : List.of();
            this.workingState = nextWorkingState != null ? nextWorkingState : WorkingStateV2.empty();
        }
        public Integer flowEffectiveLimit() { return flowEffectiveLimit; }
        public MemoryRecord flowPreferenceRecord() { return flowPreferenceRecord; }
        public Integer globalEffectiveLimit() { return globalEffectiveLimit; }
        public MemoryRecord globalPreferenceRecord() { return globalPreferenceRecord; }
        public List<SourceDto> sourcesForModel() { return sourcesForModel; }
        public Map<String, AuthorizedSource> allowedSourcesByRef() { return allowedSourcesByRef; }
        public List<ObservationDto> observations() { return observations; }
        public List<MemoryUsageRef> usageRefs() { return usageRefs; }
    }

    public record MutationDraft(
            String operation,
            String memoryType,
            String key,
            String normalizedKey,
            String scope,
            String scopeKind,
            String scopeId,
            String oldValue,
            String newValue,
            String targetFlowId,
            String targetStageId,
            String sourceExcerpt,
            int expectedMemoryVersion
    ) {}

    public sealed interface Resolution permits
            ContinueLookup,
            ExecuteQuery,
            CiteSources,
            CreateProposal,
            Clarify,
            Notice {}

    public record ContinueLookup(
            String actionType,
            String lookupKind,
            String query,
            String excerpt,
            List<String> alternatives,
            String flowId,
            String flowName
    ) implements Resolution {}

    public record ExecuteQuery(
            TicketQueryCriteria criteria,
            String scope,
            String filterDisplay,
            Integer effectiveLimit,
            String limitOriginLabel,
            MutationDraft proposalDraft,
            String suppressedMutationNote,
            List<String> sourceRefs,
            List<MemoryUsageRef> appliedMemories,
            List<MemoryUsageRef> citedMemories
    ) implements Resolution {}

    public record CiteSources(
            List<ProofDto> proofs,
            String renderedText,
            List<String> sourceRefs,
            List<MemoryUsageRef> citedMemories
    ) implements Resolution {}

    public record CreateProposal(
            MutationDraft proposalDraft,
            String renderedText,
            List<String> sourceRefs
    ) implements Resolution {}

    public record Clarify(
            String missing,
            String question,
            PendingStateV2 nextPending,
            String renderedText
    ) implements Resolution {}

    public record Notice(
            String verdict,
            String renderedText,
            List<String> sourceRefs
    ) implements Resolution {}

    public record ExecutionOutcome(
            UUID queryRef,
            TicketQueryResult queryResult
    ) {}

    public record TurnDelta(
            String kind,
            String verdict,
            String text,
            List<String> sourceRefs,
            EvidenceDto evidence,
            List<ProofDto> proofs,
            ProposalDto proposal,
            WorkingStateV2 nextWorkingState,
            String filterDigest,
            String rowsJson,
            List<MemoryUsageRef> usageLogs,
            String proposalTargetFlowId,
            String proposalTargetStageId,
            Set<String> requiredCapabilities
    ) {
        public TurnDelta {
            requiredCapabilities = requiredCapabilities == null ? Set.of() : Set.copyOf(requiredCapabilities);
        }

        public TurnDelta(
                String kind,
                String verdict,
                String text,
                List<String> sourceRefs,
                EvidenceDto evidence,
                List<ProofDto> proofs,
                ProposalDto proposal,
                WorkingStateV2 nextWorkingState,
                String filterDigest,
                String rowsJson,
                List<MemoryUsageRef> usageLogs,
                String proposalTargetFlowId,
                String proposalTargetStageId) {
            this(kind, verdict, text, sourceRefs, evidence, proofs, proposal, nextWorkingState, filterDigest, rowsJson,
                    usageLogs, proposalTargetFlowId, proposalTargetStageId, Set.of());
        }

        /** 提交前须仍然启用的能力（工单指标、引用来源类型、提案）。 */
        public TurnDelta withRequiredCapabilities(Set<String> caps) {
            return new TurnDelta(kind, verdict, text, sourceRefs, evidence, proofs, proposal, nextWorkingState,
                    filterDigest, rowsJson, usageLogs, proposalTargetFlowId, proposalTargetStageId, caps);
        }

        public TurnDelta(
                String kind,
                String verdict,
                String text,
                List<String> sourceRefs,
                EvidenceDto evidence,
                List<ProofDto> proofs,
                ProposalDto proposal,
                WorkingStateV2 nextWorkingState,
                String filterDigest,
                String rowsJson,
                List<MemoryUsageRef> usageLogs) {
            this(kind, verdict, text, sourceRefs, evidence, proofs, proposal, nextWorkingState, filterDigest, rowsJson, usageLogs, null, null);
        }
    }
}
