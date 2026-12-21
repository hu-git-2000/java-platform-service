package com.ebpm.memory.v2.gateway;

import com.ebpm.memory.v2.model.V2Dtos.TicketRowDto;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * 只读业务工单与流程目录网关：分离 DEMO 与 BUSINESS 实现，并强制同一筛选口径与总计/明细一致性。
 */
public interface TicketGateway {

    enum QueryOutcome {
        OK,
        EMPTY,
        UNAVAILABLE,
        UNSUPPORTED_TIME_FILTER,
        NO_PERMISSION
    }

    record TicketQueryCriteria(
            String tenantId,
            String userId,
            List<String> allowedDepts,
            ZoneId tenantZoneId,
            String flowId,
            String stageId,
            String status,
            String dateField,
            String period,
            List<String> ticketIds,
            Integer limit,
            String metric,
            Clock clock
    ) {}

    record TicketQueryResult(
            QueryOutcome outcome,
            String source,
            String ruleVersion,
            OffsetDateTime asOf,
            Integer total,
            List<TicketRowDto> rows,
            String errorCode,
            String errorMessage
    ) {}

    record FlowCatalogEntry(
            String flowId,
            String flowName,
            List<String> stages,
            String overdueRule,
            String ruleVersion,
            int freshnessLimitSec,
            Set<String> supportedDateFields
    ) {}

    boolean isAvailable();

    String sourceType();

    TicketQueryResult query(TicketQueryCriteria criteria);

    List<FlowCatalogEntry> findFlows(String tenantId, String flowId, String nameQuery);
}
