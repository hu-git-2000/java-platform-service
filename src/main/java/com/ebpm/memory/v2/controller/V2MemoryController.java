package com.ebpm.memory.v2.controller;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.MemoryDecisionService;
import com.ebpm.memory.v2.service.V2ApiException;
import com.ebpm.memory.v2.service.V2OperationalService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * V2 长期记忆确认、工作台查询与删除接口（M2）。
 */
@RestController
@RequestMapping("/api/v2")
public class V2MemoryController {

    private final MemoryDecisionService memoryDecisionService;
    private final EbpmProperties properties;
    private final V2OperationalService operationalService;

    public V2MemoryController(MemoryDecisionService memoryDecisionService) {
        this(memoryDecisionService, new EbpmProperties(), null);
    }

    public V2MemoryController(MemoryDecisionService memoryDecisionService, EbpmProperties properties) {
        this(memoryDecisionService, properties, null);
    }

    @Autowired
    public V2MemoryController(
            MemoryDecisionService memoryDecisionService,
            EbpmProperties properties,
            @Autowired(required = false) V2OperationalService operationalService) {
        this.memoryDecisionService = memoryDecisionService;
        this.properties = properties;
        this.operationalService = operationalService;
    }

    @PostMapping("/proposals/{proposalId}/decision")
    public ProposalDecisionReceiptDto decideProposal(
            @PathVariable UUID proposalId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody String rawJson) {
        UserContext actor = UserContextHolder.get();
        if (!isWritesAccepted(actor)) {
            throw V2ApiException.unavailable("SERVICE_FROZEN", "服务当前处于只读回退状态，已停止接收新写入", true);
        }
        if (operationalService != null && actor != null) {
            operationalService.enforceWriteRateAndQuota(actor.tenantId(), actor.userId(), false);
        }
        ProposalDecisionRequestDto request = V2TurnController.parseStrictJson(rawJson, ProposalDecisionRequestDto.class);
        return memoryDecisionService.decideProposal(actor, proposalId, idempotencyKey, request);
    }

    @GetMapping("/memories")
    public MemoryWorkbenchDto listMemories() {
        UserContext actor = UserContextHolder.get();
        return memoryDecisionService.listWorkbench(actor);
    }

    @DeleteMapping("/memories/{memoryId}")
    public MemoryDeleteReceiptDto deleteMemory(
            @PathVariable UUID memoryId,
            @RequestParam(required = false) Integer expectedVersion) {
        UserContext actor = UserContextHolder.get();
        if (!isWritesAccepted(actor)) {
            throw V2ApiException.unavailable("SERVICE_FROZEN", "服务当前处于只读回退状态，已停止接收新写入", true);
        }
        if (operationalService != null && actor != null) {
            operationalService.enforceWriteRateAndQuota(actor.tenantId(), actor.userId(), false);
        }
        return memoryDecisionService.deleteMemory(actor, memoryId, expectedVersion);
    }

    private boolean isWritesAccepted(UserContext actor) {
        if (operationalService != null) {
            return operationalService.isWritesAccepted(actor == null ? null : actor.tenantId());
        }
        return properties.getV2().isAcceptNewWrites();
    }
}
