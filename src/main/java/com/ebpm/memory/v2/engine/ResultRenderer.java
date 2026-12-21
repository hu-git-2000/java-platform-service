package com.ebpm.memory.v2.engine;

import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.gateway.TicketGateway.QueryOutcome;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryResult;
import com.ebpm.memory.v2.model.V2Dtos.*;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * 事实回答受控渲染器：Java 直接依据已核实的 Evidence、Proof、Proposal 或 Clarify 生成正文，
 * 禁止直接输出模型自由文本充当事实断言。
 */
@Component
public class ResultRenderer {

    public TurnDelta buildDelta(
            TurnContext ctx,
            Resolution resolution,
            ExecutionOutcome outcome,
            WorkingStateV2 nextWorkingState,
            UUID generatedProposalId,
            String filterDigest,
            String rowsJson,
            List<MemoryUsageRef> allUsageLogs) {

        if (resolution instanceof ExecuteQuery eq && outcome != null && outcome.queryResult() != null) {
            TicketQueryResult qr = outcome.queryResult();
            if (qr.outcome() == QueryOutcome.UNAVAILABLE) {
                String msg = "数据源暂不可用（" + qr.errorMessage() + "）。"
                        + (eq.proposalDraft() != null ? "查询失败，长期默认设置未修改。" : "");
                return new TurnDelta(
                        "NOTICE", "UNAVAILABLE", msg, eq.sourceRefs(),
                        null, null, null, nextWorkingState, filterDigest, "[]", allUsageLogs
                );
            }
            if (qr.outcome() == QueryOutcome.NO_PERMISSION) {
                return new TurnDelta(
                        "NOTICE", "UNSUPPORTED", "当前账号未分配部门查看权限，无法查询工单。", eq.sourceRefs(),
                        null, null, null, nextWorkingState, filterDigest, "[]", allUsageLogs
                );
            }
            if (qr.outcome() == QueryOutcome.UNSUPPORTED_TIME_FILTER) {
                return new TurnDelta(
                        "NOTICE", "UNSUPPORTED", qr.errorMessage(), eq.sourceRefs(),
                        null, null, null, nextWorkingState, filterDigest, "[]", allUsageLogs
                );
            }

            EvidenceDto evidence = new EvidenceDto(
                    outcome.queryRef(),
                    qr.source(),
                    qr.asOf().toString(),
                    eq.scope(),
                    eq.filterDisplay(),
                    qr.ruleVersion(),
                    qr.total(),
                    qr.rows().size(),
                    qr.rows()
            );

            ProposalDto proposalDto = buildProposalDto(ctx, generatedProposalId, eq.proposalDraft());
            String verdict = qr.outcome() == QueryOutcome.EMPTY ? "EMPTY" : "VERIFIED";
            String text = renderTicketText(eq, qr, proposalDto);

            return new TurnDelta(
                    "TICKETS", verdict, text, eq.sourceRefs(),
                    evidence, null, proposalDto, nextWorkingState, filterDigest, rowsJson, allUsageLogs,
                    eq.proposalDraft() != null ? eq.proposalDraft().targetFlowId() : null,
                    eq.proposalDraft() != null ? eq.proposalDraft().targetStageId() : null
            );
        }

        if (resolution instanceof CiteSources cs) {
            return new TurnDelta(
                    "SOURCE", "VERIFIED", cs.renderedText(), cs.sourceRefs(),
                    null, cs.proofs(), null, nextWorkingState, null, null, allUsageLogs
            );
        }

        if (resolution instanceof CreateProposal cp) {
            ProposalDto proposalDto = buildProposalDto(ctx, generatedProposalId, cp.proposalDraft());
            return new TurnDelta(
                    "PROPOSAL", "PENDING", cp.renderedText(), cp.sourceRefs(),
                    null, null, proposalDto, nextWorkingState, null, null, allUsageLogs,
                    cp.proposalDraft() != null ? cp.proposalDraft().targetFlowId() : null,
                    cp.proposalDraft() != null ? cp.proposalDraft().targetStageId() : null
            );
        }

        if (resolution instanceof Clarify cl) {
            return new TurnDelta(
                    "NOTICE", "CLARIFY", cl.renderedText(), List.of(),
                    null, null, null, nextWorkingState, null, null, allUsageLogs
            );
        }

        Notice notice = (Notice) resolution;
        return new TurnDelta(
                "NOTICE", notice.verdict(), notice.renderedText(), notice.sourceRefs(),
                null, null, null, nextWorkingState, null, null, allUsageLogs
        );
    }

    private String renderTicketText(ExecuteQuery eq, TicketQueryResult qr, ProposalDto proposalDto) {
        String sourceTag = "DEMO".equals(qr.source()) ? "【演示数据】" : "【业务数据源】";
        String totalDesc = qr.total() != null ? ("共 " + qr.total() + " 条") : "全集总数未知";

        StringBuilder sb = new StringBuilder();
        sb.append(sourceTag).append("截至 ").append(qr.asOf())
                .append("，按条件「").append(eq.filterDisplay()).append("」查询：");

        if (qr.outcome() == QueryOutcome.EMPTY) {
            sb.append("当前授权范围内未查到符合条件的工单（0 条）。");
        } else if ("COUNT".equals(eq.criteria().metric())) {
            sb.append(totalDesc).append("。");
        } else {
            sb.append(totalDesc).append("，本次列出 ").append(qr.rows().size()).append(" 条");
            if (eq.effectiveLimit() != null && eq.limitOriginLabel() != null) {
                sb.append("（展示上限 ").append(eq.effectiveLimit()).append("，依据：").append(eq.limitOriginLabel()).append("）");
            }
            sb.append("。");
            if (!qr.rows().isEmpty()) {
                TicketRowDto top = qr.rows().getFirst();
                sb.append("当前最靠前工单为 ").append(top.ticketId())
                        .append("（环节：").append(top.stageId())
                        .append("，状态：").append(top.status())
                        .append(top.ownerLabel() != null ? "，负责人：" + top.ownerLabel() : "")
                        .append(top.overdueDays() != null ? "，滞后 " + top.overdueDays() + " 天" : "")
                        .append("）。");
            }
        }

        if (eq.suppressedMutationNote() != null && !eq.suppressedMutationNote().isBlank()) {
            sb.append(" ").append(eq.suppressedMutationNote());
        } else if (proposalDto != null) {
            sb.append(" 另有长期变更提案（").append(proposalDto.key()).append("）待你确认，确认前不生效。");
        }
        return sb.toString();
    }

    private ProposalDto buildProposalDto(TurnContext ctx, UUID proposalId, MutationDraft draft) {
        if (draft == null || proposalId == null || !"NORMAL".equals(ctx.mode())) {
            return null;
        }
        String expiresAt = OffsetDateTime.now(ctx.clock().withZone(ZoneOffset.UTC)).plusHours(24).toString();
        return new ProposalDto(
                proposalId,
                draft.operation(),
                draft.memoryType(),
                draft.key(),
                draft.scope(),
                draft.oldValue(),
                draft.newValue(),
                draft.sourceExcerpt(),
                draft.expectedMemoryVersion(),
                expiresAt
        );
    }
}
