package com.ebpm.memory.controller;

import com.ebpm.memory.model.MemoryDtos.*;
import com.ebpm.memory.model.SessionDtos;
import com.ebpm.memory.service.MemoryService;
import com.ebpm.memory.service.SessionService;
import com.ebpm.memory.service.TicketBizService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/internal")
@ConditionalOnProperty(name = "ebpm.legacy-v1.enabled", havingValue = "true")
public class InternalAgentController {

    private final MemoryService memoryService;
    private final TicketBizService ticketBizService;
    private final SessionService sessionService;

    public InternalAgentController(MemoryService memoryService, TicketBizService ticketBizService,SessionService sessionService) {
        this.memoryService = memoryService;
        this.ticketBizService = ticketBizService;
        this.sessionService = sessionService;
    }

    @GetMapping("/memory/push")
    public PushMemoryBundle getPushMemories(
            @RequestParam(defaultValue = "") String flowId,
            @RequestParam(defaultValue = "8") int maxItems,
            @RequestParam(defaultValue = "600") int maxChars) {
        return memoryService.loadPushMemories(flowId, maxItems, maxChars);
    }

    @GetMapping("/memory/search")
    public MemorySearchResult searchMemory(@RequestParam(defaultValue = "") String q) {
        return memoryService.searchMemories(q);
    }

    @PostMapping("/memory/upsert")
    public UserMemoryView agentUpsert(@RequestBody MemoryUpsertRequest req) {
        return memoryService.upsertMemory(req, "AGENT_TOOL");
    }

    @DeleteMapping("/memory")
    public Map<String, Object> agentDelete(@RequestParam String memoryKey,
                                           @RequestParam(defaultValue = "用户要求遗忘") String sourceMsg) {
        boolean deleted = memoryService.deleteMemory(memoryKey, "AGENT_TOOL", sourceMsg);
        return Map.of("deleted", deleted, "memoryKey", memoryKey);
    }

    @PostMapping("/biz/tickets/query")
    public List<BizTicketView> queryTickets(@RequestBody(required = false) TicketQueryRequest req) {
        return ticketBizService.queryTickets(req);
    }

    @GetMapping("/biz/flows")
    public List<FlowKnowledgeView> getFlows(@RequestParam(defaultValue = "") String flowId) {
        return ticketBizService.getFlowKnowledge(flowId);
    }
    @PostMapping("/session/commit")
    public Map<String, Object> commitSession(@RequestBody SessionDtos.SessionCommitRequest req) {
        sessionService.commitTurn(req);
        return Map.of("committed", true, "sessionId", req.sessionId());
    }

}