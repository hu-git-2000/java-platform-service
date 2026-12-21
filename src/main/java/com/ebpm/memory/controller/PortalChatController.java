package com.ebpm.memory.controller;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.MemoryDtos.PushMemoryBundle;
import com.ebpm.memory.model.SessionDtos.*;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.service.MemoryService;
import com.ebpm.memory.service.SessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
@ConditionalOnProperty(name = "ebpm.legacy-v1.enabled", havingValue = "true")
public class PortalChatController {

    private final SessionService sessionService;
    private final MemoryService memoryService;
    private final EbpmProperties properties;
    private final RestClient restClient;
    private final String pythonBaseUrl;

    public PortalChatController(
            SessionService sessionService,
            MemoryService memoryService,
            EbpmProperties properties,
            @Value("${agent.python-url:http://localhost:8001}") String pythonBaseUrl) {
        this.sessionService = sessionService;
        this.memoryService = memoryService;
        this.properties = properties;
        this.pythonBaseUrl = pythonBaseUrl.replaceAll("/+$", "");

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(120)); // 给大模型多轮工具调用留足时间
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody PortalChatRequest req) {
        if (req.message() == null || req.message().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "message 不能为空");
        }

        UserContext ctx = UserContextHolder.get();
        String sessionId = (req.sessionId() == null || req.sessionId().isBlank())
                ? "sess_" + UUID.randomUUID().toString().substring(0, 8)
                : req.sessionId().trim();
        PageContextDto pageCtx = req.pageContext() != null
                ? req.pageContext()
                : new PageContextDto("chat", "", "", "本月", List.of());

        // 1. 读出短期会话状态 + 预加载 Push 热记忆
        SessionLoadResult session = sessionService.loadOrCreateSession(sessionId, req.message());
        PushMemoryBundle pushBundle = memoryService.loadPushMemories(pageCtx.flowId(), 8, 600);

        // 2. 打包发往 Python 认知编排层（注入后端认证的真实 UserContext）
        Map<String, Object> sessionPayload = Map.of(
                "sessionId", session.sessionId(),
                "title", session.title(),
                "workingState", session.workingState(),
                "rollingSummary", session.rollingSummary(),
                "unsummarizedMessages", session.unsummarizedMessages()
        );

        Map<String, Object> pythonBody = new HashMap<>();
        pythonBody.put("user", ctx);
        pythonBody.put("pageContext", pageCtx);
        pythonBody.put("pushBundle", pushBundle);
        pythonBody.put("session", sessionPayload);
        pythonBody.put("message", req.message().trim());
        pythonBody.put("incognito", Boolean.TRUE.equals(req.incognito()));

        // V2 M0 安全边界：模型地址与密钥由服务端统一托管，默认和生产禁止浏览器覆盖透传
        if (properties.getLlm().isAllowClientOverride()) {
            if (req.llmApiKey() != null && !req.llmApiKey().isBlank()) {
                pythonBody.put("llmApiKey", req.llmApiKey().trim());
            }
            if (req.llmBaseUrl() != null && !req.llmBaseUrl().isBlank()) {
                pythonBody.put("llmBaseUrl", req.llmBaseUrl().trim());
            }
            if (req.llmModel() != null && !req.llmModel().isBlank()) {
                pythonBody.put("llmModel", req.llmModel().trim());
            }
        }

        try {
            return restClient.post()
                    .uri(pythonBaseUrl + "/agent/chat")
                    .header("X-User-Id", ctx.userId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(pythonBody)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "调用推理编排服务失败，请稍后重试");
        }
    }

    @GetMapping("/sessions")
    public List<SessionSummaryView> listSessions() {
        return sessionService.listMySessions();
    }

    @GetMapping("/sessions/{sessionId}")
    public SessionLoadResult getSessionDetail(@PathVariable String sessionId) {
        return sessionService.loadOrCreateSession(sessionId, "");
    }

    @PostMapping("/sessions/{sessionId}/archive")
    public Map<String, Object> archiveSession(@PathVariable String sessionId,
                                              @RequestParam(defaultValue = "true") boolean archived) {
        sessionService.archiveSession(sessionId, archived);
        return Map.of("sessionId", sessionId, "archived", archived);
    }
}