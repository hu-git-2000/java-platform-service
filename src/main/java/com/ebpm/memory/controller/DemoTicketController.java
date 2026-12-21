package com.ebpm.memory.controller;

import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.service.DemoTicketService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 仅在演示模式（ebpm.demo.enabled=true）暴露的隔离演示接口（包含演示身份列表与模拟工单操作）。
 */
@RestController
@RequestMapping("/api")
@ConditionalOnProperty(name = "ebpm.demo.enabled", havingValue = "true")
public class DemoTicketController {

    private final DemoTicketService demoTicketService;

    public DemoTicketController(DemoTicketService demoTicketService) {
        this.demoTicketService = demoTicketService;
    }

    @GetMapping("/demo/users")
    public List<Map<String, String>> listDemoUsers() {
        return demoTicketService.listDemoUsers();
    }

    @GetMapping("/demo/tickets")
    public Map<String, Object> listDemoTickets(@RequestParam(defaultValue = "") String status) {
        UserContext actor = UserContextHolder.get();
        List<Map<String, Object>> tickets = demoTicketService.listAuthorizedDemoTickets(actor.tenantId(), actor.allowedDepts(), status);
        return Map.of("count", tickets.size(), "tickets", tickets);
    }

    @PostMapping("/tickets/simulate-complete")
    public Map<String, Object> completeTickets(@RequestParam(defaultValue = "2") int count) {
        int updated = demoTicketService.simulateCompleteP02(count);
        return Map.of("completedCount", updated, "source", "DEMO");
    }

    @PostMapping("/tickets/reset")
    public Map<String, Object> resetTickets() {
        return Map.of("resetCount", demoTicketService.resetAllDemoTickets(), "source", "DEMO");
    }
}
