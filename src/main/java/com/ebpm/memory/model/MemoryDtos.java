package com.ebpm.memory.model;

import java.sql.Timestamp;
import java.util.List;

public class MemoryDtos {

    /** 长期记忆条目（附带实时算出的衰减分 decayScore） */
    public record UserMemoryView(
            Long id,
            String memoryType,
            String slotTopic,
            String memoryKey,
            String memoryValue,
            String scopeRef,
            boolean isAlwaysOn,
            String sourceMsg,
            int hitCount,
            Timestamp lastUsedAt,
            Timestamp updatedAt,
            double decayScore
    ) {}

    /** Push 预加载预览结果（直观看到预算截断了哪些、保留了哪些） */
    public record PushMemoryBundle(
            List<UserMemoryView> selected,
            List<UserMemoryView> droppedByBudget,
            int totalChars,
            int maxChars
    ) {}

    /** 用于审计日志 JSON 快照序列化（支持 DELETE 后完整复活） */
    public record MemorySnapshot(
            String memoryType,
            String slotTopic,
            String memoryKey,
            String memoryValue,
            String scopeRef,
            boolean isAlwaysOn
    ) {}

    /** 新增/更新记忆请求 */
    public record MemoryUpsertRequest(
            String memoryType,
            String slotTopic,
            String memoryKey,
            String memoryValue,
            String scopeRef,
            Boolean isAlwaysOn,
            String sourceMsg
    ) {}

    /** 审计流水视图 */
    public record MemoryAuditView(
            Long id,
            Long memoryId,
            String memoryKey,
            String event,
            String oldValue,
            String newValue,
            String operatorType,
            String sourceMsg,
            Timestamp createdAt
    ) {}

    /** 历史归档会话摘要（④ 历史经历层） */
    public record ArchivedExperience(
            String sessionId,
            String title,
            String rollingSummary,
            Timestamp updatedAt
    ) {}

    /** Pull 搜索工具返回结果 */
    public record MemorySearchResult(
            List<UserMemoryView> memories,
            List<ArchivedExperience> archivedExperiences
    ) {}

    /** 实时业务工单 */
    public record BizTicketView(
            String ticketId,
            String flowId,
            String stageName,
            String dept,
            String ownerName,
            int overdueDays,
            String status
    ) {}

    /** 工单查询请求 */
    public record TicketQueryRequest(
            String flowId,
            String stageName,
            List<String> ticketIds,
            String status,
            Integer limit
    ) {}

    /** 工单状态批量更新请求（全参数化，无任何写死默认值） */
    public record TicketStatusUpdateRequest(
            String flowId,
            String stageName,
            List<String> ticketIds,
            String fromStatus,
            String toStatus,
            Integer limit
    ) {}

    /** 企业流程规范（⑤ 企业知识层只读定义） */
    public record FlowKnowledgeView(
            String flowId,
            String flowName,
            List<String> stages,
            String overdueRule
    ) {}
}