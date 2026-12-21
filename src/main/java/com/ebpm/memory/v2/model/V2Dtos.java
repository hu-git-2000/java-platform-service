package com.ebpm.memory.v2.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 对齐 openapi-v2.json (2.0.0-draft.3) 的强类型契约模型。
 */
public class V2Dtos {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PageDto(
            String flowId,
            String stageId,
            String dateField,
            String period,
            List<String> selectedTicketIds
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorDto(
            String code,
            String message,
            boolean retryable,
            UUID traceId
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnRequestDto(
            UUID sessionId,
            Integer expectedSessionVersion,
            String mode,
            String intent,
            String message,
            PageDto page
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PrivateRequestDto(
            String intent,
            String message,
            PageDto page
    ) {}

    public record ReceiptDto(
            UUID turnId,
            UUID sessionId,
            int pollAfterMs
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TicketRowDto(
            String ticketId,
            String flowId,
            String stageId,
            String status,
            Integer overdueDays,
            String ownerLabel,
            String dueAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EvidenceDto(
            UUID queryRef,
            String source,
            String asOf,
            String scope,
            String filterDisplay,
            String ruleVersion,
            Integer total,
            int returned,
            List<TicketRowDto> rows
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProposalDto(
            UUID proposalId,
            String operation,
            String memoryType,
            String key,
            String scope,
            String oldValue,
            String newValue,
            String sourceExcerpt,
            int expectedMemoryVersion,
            String expiresAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProofDto(
            String ref,
            String sourceKind,
            String field,
            int version,
            String asOf
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResultDto(
            List<String> sourceRefs,
            Integer sessionVersion,
            String kind,
            String verdict,
            String text,
            EvidenceDto evidence,
            ProposalDto proposal,
            List<ProofDto> proofs
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PrivateResultDto(
            String kind,
            String verdict,
            String text,
            EvidenceDto evidence,
            List<ProofDto> proofs
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnStatusDto(
            UUID turnId,
            UUID sessionId,
            String status,
            Integer pollAfterMs,
            ResultDto result,
            ErrorDto error
    ) {}

    public record CancelledDto(
            UUID turnId,
            UUID sessionId,
            String status
    ) {}

    public record HistoryMessageDto(
            int seq,
            String role,
            String content
    ) {}

    public record SourceDto(
            String ref,
            String kind,
            int version,
            String content
    ) {}

    public record ObservationDto(
            int step,
            String action,
            List<SourceDto> items,
            String match
    ) {}

    public record PendingQuestionDto(
            String missing,
            String question
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepRequestDto(
            UUID requestRef,
            int step,
            String mode,
            String intent,
            String message,
            PageDto page,
            String summary,
            List<HistoryMessageDto> recent,
            List<String> focusTicketIds,
            List<String> filters,
            List<SourceDto> sources,
            List<ObservationDto> observations,
            String profile,
            int inputTokenLimit,
            int pushTokenLimit,
            String deadline,
            List<String> capabilities,
            PendingQuestionDto pending
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryOriginDto(
            String from,
            String excerpt,
            String ref
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryBasisDto(
            QueryOriginDto metric,
            QueryOriginDto scope,
            QueryOriginDto flowId,
            QueryOriginDto stageId,
            QueryOriginDto dateField,
            QueryOriginDto period,
            QueryOriginDto selectedTicketIds,
            QueryOriginDto status,
            QueryOriginDto limit
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MutationDto(
            String operation,
            String type,
            String key,
            String scope,
            String value,
            String targetFlowId,
            String targetStageId,
            String sourceExcerpt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActionDto(
            String action,
            String query,
            String kind,
            String excerpt,
            List<String> alternatives,
            String flowId,
            String name,
            PageDto filters,
            String status,
            Integer limit,
            String scope,
            String aliasRef,
            MutationDto mutation,
            String metric,
            QueryBasisDto basis,
            String ref,
            String field,
            String missing,
            String reason
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepResponseDto(
            UUID requestRef,
            ActionDto decision,
            List<String> sentRefs,
            List<String> droppedRefs,
            int inputTokens,
            String meter,
            String promptVersion
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WorkingStateV2(
            List<String> focusTicketIds,
            Map<String, Object> activeFilters,
            String lastScope,
            Integer lastTotal,
            UUID lastQueryRef,
            String lastAsOf,
            String lastRuleVersion,
            PendingStateV2 pending
    ) {
        public WorkingStateV2 {
            focusTicketIds = focusTicketIds != null ? focusTicketIds : List.of();
            activeFilters = activeFilters != null ? activeFilters : Map.of();
        }

        public static WorkingStateV2 empty() {
            return new WorkingStateV2(List.of(), Map.of(), null, null, null, null, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProposalDecisionRequestDto(
            String decision,
            Integer expectedMemoryVersion
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProposalDecisionReceiptDto(
            UUID proposalId,
            String state,
            UUID memoryId,
            Integer newVersion
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ArchiveRequestDto(
            Integer expectedSessionVersion
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ArchiveReceiptDto(
            UUID sessionId,
            int archiveEpoch,
            int targetSeq,
            int coveredSeq,
            int sessionVersion,
            String state
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ArchiveStatusDto(
            UUID sessionId,
            int archiveEpoch,
            int targetSeq,
            int coveredSeq,
            int sessionVersion,
            String state,
            ErrorDto error
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SummaryRequestDto(
            UUID requestRef,
            String kind,
            int previousThrough,
            String previousSummary,
            List<HistoryMessageDto> messages,
            List<Integer> excludedSeqs,
            int targetSeq,
            String profile,
            String deadline
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SummaryResponseDto(
            UUID requestRef,
            int throughSeq,
            String summary,
            List<Integer> sourceSeqs,
            List<String> openItems
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemoryItemViewDto(
            UUID memoryId,
            String type,
            String scopeKind,
            String scopeId,
            String key,
            String value,
            String targetFlowId,
            String targetStageId,
            int activeVersion,
            String state,
            String updatedAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PendingProposalViewDto(
            UUID proposalId,
            String operation,
            String memoryType,
            String key,
            String scope,
            String oldValue,
            String newValue,
            String targetFlowId,
            String targetStageId,
            String sourceExcerpt,
            int expectedMemoryVersion,
            String expiresAt,
            String createdAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuditEventViewDto(
            UUID id,
            String event,
            String entityRef,
            Integer oldVersion,
            Integer newVersion,
            String createdAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemoryWorkbenchDto(
            long memoryEpoch,
            List<MemoryItemViewDto> memories,
            List<PendingProposalViewDto> pendingProposals,
            List<AuditEventViewDto> recentAudits
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemoryDeleteReceiptDto(
            UUID memoryId,
            boolean deleted,
            int oldVersion,
            long memoryEpoch,
            String deletedAt
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PendingStateV2(
            String missing,
            String question,
            String flowId,
            String stageId,
            String dateField,
            String period,
            String status,
            String metric,
            Integer explicitLimit,
            List<String> candidateTicketIds,
            int clarifyCount,
            String expiresAt
    ) {}
}
