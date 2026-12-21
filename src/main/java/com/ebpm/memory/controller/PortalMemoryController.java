package com.ebpm.memory.controller;

import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.MemoryDtos.*;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.service.MemoryService;
import com.ebpm.memory.service.TicketBizService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@ConditionalOnProperty(name = "ebpm.legacy-v1.enabled", havingValue = "true")
public class PortalMemoryController {

    private final MemoryService memoryService;
    private final TicketBizService ticketBizService;

    public PortalMemoryController(MemoryService memoryService, TicketBizService ticketBizService) {
        this.memoryService = memoryService;
        this.ticketBizService = ticketBizService;
    }

    @GetMapping("/whoami")
    public UserContext whoami() {
        return UserContextHolder.get();
    }

    @GetMapping("/memories")
    public List<UserMemoryView> listMemories() {
        return memoryService.listMyMemories();
    }

    @GetMapping("/memories/push-preview")
    public PushMemoryBundle previewPush(
            @RequestParam(defaultValue = "") String flowId,
            @RequestParam(defaultValue = "8") int maxItems,
            @RequestParam(defaultValue = "600") int maxChars) {
        return memoryService.loadPushMemories(flowId, maxItems, maxChars);
    }

    @PostMapping("/memories")
    public UserMemoryView saveOrUpdate(@RequestBody MemoryUpsertRequest req) {
        return memoryService.upsertMemory(req, "USER_UI");
    }

    @DeleteMapping("/memories")
    public Map<String, Object> delete(@RequestParam String memoryKey) {
        boolean deleted = memoryService.deleteMemory(memoryKey, "USER_UI", "界面手动删除");
        return Map.of("deleted", deleted, "memoryKey", memoryKey);
    }

    @GetMapping("/memories/audits")
    public List<MemoryAuditView> audits() {
        return memoryService.listMyAudits();
    }

    @PostMapping("/memories/audits/{auditId}/rollback")
    public Map<String, String> rollback(@PathVariable Long auditId) {
        return Map.of("message", memoryService.rollbackAudit(auditId));
    }

    @GetMapping("/flows")
    public List<FlowKnowledgeView> listFlows(@RequestParam(defaultValue = "") String flowId) {
        return ticketBizService.getFlowKnowledge(flowId);
    }

    @PostMapping("/tickets/query")
    public Map<String, Object> queryTickets(@RequestBody(required = false) TicketQueryRequest req) {
        UserContext ctx = UserContextHolder.get();
        List<BizTicketView> tickets = ticketBizService.queryTickets(req);
        return Map.of(
                "currentUser", ctx.displayName(),
                "allowedDepts", ctx.allowedDepts(),
                "count", tickets.size(),
                "tickets", tickets
        );
    }
}