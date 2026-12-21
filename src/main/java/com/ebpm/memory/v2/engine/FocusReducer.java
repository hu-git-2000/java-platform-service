package com.ebpm.memory.v2.engine;

import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.gateway.TicketGateway.QueryOutcome;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryCriteria;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryResult;
import com.ebpm.memory.v2.model.V2Dtos.TicketRowDto;
import com.ebpm.memory.v2.model.V2Dtos.WorkingStateV2;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 短期任务焦点状态归约器（FocusReducer）：
 * - 查询成功且有数据时更新焦点与筛选条件；
 * - 完整查询结果为 EMPTY 时清空当前任务的旧焦点（禁止沿用过期 ID）；
 * - 源不可用/无权限时保留授权范围内的旧状态且绝不伪造空集；
 * - 切换流程时重建焦点并清掉不再适用的条件；
 * - 澄清时保存待补任务。
 */
@Component
public class FocusReducer {

    public WorkingStateV2 reduce(WorkingStateV2 prev, Resolution resolution, ExecutionOutcome outcome) {
        WorkingStateV2 current = prev != null ? prev : WorkingStateV2.empty();

        if (resolution instanceof Clarify clarify) {
            return new WorkingStateV2(
                    current.focusTicketIds(),
                    current.activeFilters(),
                    current.lastScope(),
                    current.lastTotal(),
                    current.lastQueryRef(),
                    current.lastAsOf(),
                    current.lastRuleVersion(),
                    clarify.nextPending()
            );
        }

        if (resolution instanceof ExecuteQuery eq && outcome != null && outcome.queryResult() != null) {
            TicketQueryResult qr = outcome.queryResult();
            TicketQueryCriteria c = eq.criteria();

            if (qr.outcome() == QueryOutcome.UNAVAILABLE
                    || qr.outcome() == QueryOutcome.NO_PERMISSION
                    || qr.outcome() == QueryOutcome.UNSUPPORTED_TIME_FILTER) {
                // 失败不写虚假空集、不覆盖有效旧焦点，只清除过期 pending
                return new WorkingStateV2(
                        current.focusTicketIds(),
                        current.activeFilters(),
                        current.lastScope(),
                        current.lastTotal(),
                        current.lastQueryRef(),
                        current.lastAsOf(),
                        current.lastRuleVersion(),
                        null
                );
            }

            Map<String, Object> nextFilters = new LinkedHashMap<>();
            if (c.flowId() != null) nextFilters.put("flowId", c.flowId());
            if (c.stageId() != null) nextFilters.put("stageId", c.stageId());
            if (c.dateField() != null) nextFilters.put("dateField", c.dateField());
            if (c.period() != null) nextFilters.put("period", c.period());
            if (c.status() != null) nextFilters.put("status", c.status());

            if (qr.outcome() == QueryOutcome.EMPTY) {
                return new WorkingStateV2(
                        List.of(),
                        nextFilters,
                        eq.scope(),
                        0,
                        outcome.queryRef(),
                        qr.asOf().toString(),
                        qr.ruleVersion(),
                        null
                );
            }

            // QueryOutcome.OK
            Object prevFlow = current.activeFilters().get("flowId");
            boolean flowChanged = prevFlow != null && c.flowId() != null && !Objects.equals(prevFlow, c.flowId());
            List<String> nextFocus;
            if (!qr.rows().isEmpty()) {
                nextFocus = qr.rows().stream().map(TicketRowDto::ticketId).toList();
            } else if ("DISPLAYED_IDS".equals(eq.scope()) && c.ticketIds() != null) {
                nextFocus = List.copyOf(c.ticketIds());
            } else if (flowChanged) {
                nextFocus = List.of();
            } else {
                nextFocus = current.focusTicketIds();
            }

            return new WorkingStateV2(
                    nextFocus,
                    nextFilters,
                    eq.scope(),
                    qr.total(),
                    outcome.queryRef(),
                    qr.asOf().toString(),
                    qr.ruleVersion(),
                    null
            );
        }

        return current;
    }
}
