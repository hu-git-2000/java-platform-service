package com.ebpm.memory.v2.controller;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.MemoryDecisionService;
import com.ebpm.memory.v2.service.V2ApiException;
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

    public V2MemoryController(MemoryDecisionService memoryDecisionService) {
        this(memoryDecisionService, new EbpmProperties());
    }

    @Autowired
    public V2MemoryController(MemoryDecisionService memoryDecisionService, EbpmProperties properties) {
        this.memoryDecisionService = memoryDecisionService;
        this.properties = properties;
    }

    @PostMapping("/proposals/{proposalId}/decision")
    public ProposalDecisionReceiptDto decideProposal(
            @PathVariable UUID proposalId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody String rawJson) {
        if (!properties.getV2().isAcceptNewWrites()) {
            throw V2ApiException.unavailable("SERVICE_FROZEN", "服务当前处于只读回退状态，已停止接收新写入", true);
        }
        ProposalDecisionRequestDto request = V2TurnController.parseStrictJson(rawJson, ProposalDecisionRequestDto.class);
        UserContext actor = UserContextHolder.get();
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
        if (!properties.getV2().isAcceptNewWrites()) {
            throw V2ApiException.unavailable("SERVICE_FROZEN", "服务当前处于只读回退状态，已停止接收新写入", true);
        }
        UserContext actor = UserContextHolder.get();
        return memoryDecisionService.deleteMemory(actor, memoryId, expectedVersion);
    }
}
