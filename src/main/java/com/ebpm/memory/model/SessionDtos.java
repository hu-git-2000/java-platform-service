package com.ebpm.memory.model;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

public class SessionDtos {

    /**
     * ② 短期记忆 · 任务工作状态（使用紧凑构造器兜底，防止 DB 存 '{}' 时反序列化出 null）
     */
    public record WorkingStateDto(
            List<String> focusTicketIds,
            Map<String, Object> activeFilters
    ) {
        public WorkingStateDto {
            focusTicketIds = focusTicketIds != null ? focusTicketIds : List.of();
            activeFilters = activeFilters != null ? activeFilters : Map.of();
        }
    }

    /** ② 短期记忆 · 单条对话消息 */
    public record SessionMessageDto(
            Long id,
            String role,
            String content,
            boolean isSummarized,
            Timestamp createdAt
    ) {}

    /** 会话加载结果（既包含全量历史用于展示，也包含未压缩消息用于滑动窗口） */
    public record SessionLoadResult(
            String sessionId,
            String title,
            WorkingStateDto workingState,
            String rollingSummary,
            boolean isArchived,
            List<SessionMessageDto> unsummarizedMessages,
            List<SessionMessageDto> allMessages
    ) {}

    /** 会话列表简图（右侧/左侧会话栏 + 归档经验） */
    public record SessionSummaryView(
            String sessionId,
            String title,
            WorkingStateDto workingState,
            String rollingSummary,
            boolean isArchived,
            Timestamp updatedAt
    ) {}

    /** Python 推理完成后回调 Java 落盘的提交体 */
    public record SessionCommitRequest(
            String sessionId,
            String title,
            String userMessage,
            String assistantMessage,
            WorkingStateDto workingState,
            String newRollingSummary,
            List<Long> summarizedMessageIds
    ) {}

    /** ① 当前环境 · 前端页面快照 */
    public record PageContextDto(
            String pageType,
            String flowId,
            String stageName,
            String timeRange,
            List<String> selectedTicketIds
    ) {
        public PageContextDto {
            pageType = (pageType == null || pageType.isBlank()) ? "chat" : pageType;
            flowId = flowId == null ? "" : flowId;
            stageName = stageName == null ? "" : stageName;
            timeRange = (timeRange == null || timeRange.isBlank()) ? "本月" : timeRange;
            selectedTicketIds = selectedTicketIds != null ? selectedTicketIds : List.of();
        }
    }

    /** 前端发给 Java /api/chat 的聊天请求 */
    public record PortalChatRequest(
            String sessionId,
            String message,
            PageContextDto pageContext,
            Boolean incognito,
            String llmApiKey,
            String llmBaseUrl,
            String llmModel
    ) {}
}