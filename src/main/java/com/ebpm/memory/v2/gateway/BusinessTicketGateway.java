package com.ebpm.memory.v2.gateway;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 生产业务工单适配器占位实现：在未接通经批准的企业只读工单源之前，明确返回 UNAVAILABLE，
 * 绝不回退到演示库或编造零结果。
 */
@Service
@ConditionalOnProperty(name = "ebpm.demo.enabled", havingValue = "false", matchIfMissing = true)
public class BusinessTicketGateway implements TicketGateway {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public String sourceType() {
        return "BUSINESS";
    }

    @Override
    public TicketQueryResult query(TicketQueryCriteria criteria) {
        OffsetDateTime asOf = OffsetDateTime.now(criteria.clock().withZone(criteria.tenantZoneId()));
        return new TicketQueryResult(
                QueryOutcome.UNAVAILABLE,
                sourceType(),
                "business-unconfigured",
                asOf,
                null,
                List.of(),
                "SOURCE_UNAVAILABLE",
                "真实业务工单数据源暂未接入或当前不可用"
        );
    }

    @Override
    public List<FlowCatalogEntry> findFlows(String tenantId, String flowId, String nameQuery) {
        return List.of();
    }
}
