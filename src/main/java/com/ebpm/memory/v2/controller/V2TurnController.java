package com.ebpm.memory.v2.controller;

import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.TurnCoordinator;
import com.ebpm.memory.v2.service.V2ApiException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * V2 对话轮次公开接口（严格对齐 openapi-v2.json 2.0.0-draft.3：拒绝未知字段与非法 null）。
 */
@RestController
@RequestMapping("/api/v2")
public class V2TurnController {

    private static final ObjectMapper STRICT_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final TurnCoordinator turnCoordinator;

    public V2TurnController(TurnCoordinator turnCoordinator) {
        this.turnCoordinator = turnCoordinator;
    }

    @PostMapping("/turns")
    public ResponseEntity<ReceiptDto> startTurn(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody String rawJson) {
        TurnRequestDto request = parseStrictJson(rawJson, TurnRequestDto.class);
        UserContext actor = UserContextHolder.get();
        ReceiptDto receipt = turnCoordinator.submitTurn(actor, idempotencyKey, request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(receipt);
    }

    @GetMapping("/turns/{turnId}")
    public TurnStatusDto getTurn(@PathVariable UUID turnId) {
        UserContext actor = UserContextHolder.get();
        return turnCoordinator.getTurnStatus(actor, turnId);
    }

    @PostMapping("/turns/{turnId}/cancel")
    public CancelledDto cancelTurn(
            @PathVariable UUID turnId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        UserContext actor = UserContextHolder.get();
        return turnCoordinator.cancelTurn(actor, turnId, idempotencyKey);
    }

    @PostMapping("/private-turns")
    public ResponseEntity<PrivateResultDto> privateTurn(@RequestBody String rawJson) {
        PrivateRequestDto request = parseStrictJson(rawJson, PrivateRequestDto.class);
        UserContext actor = UserContextHolder.get();
        PrivateResultDto result = turnCoordinator.executePrivateTurn(actor, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(result);
    }

    public static <T> T parseStrictJson(String rawJson, Class<T> targetClass) {
        if (rawJson == null || rawJson.isBlank()) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "请求体不能为空");
        }
        try {
            JsonNode tree = STRICT_MAPPER.readTree(rawJson);
            if (!tree.isObject()) {
                throw V2ApiException.badRequest("INVALID_REQUEST", "请求体必须为 JSON 对象");
            }
            rejectNullNodes(tree);
            return STRICT_MAPPER.treeToValue(tree, targetClass);
        } catch (V2ApiException ex) {
            throw ex;
        } catch (JacksonException ex) {
            throw V2ApiException.badRequest("INVALID_REQUEST", "请求体包含未定义字段或格式不合法");
        }
    }

    private static void rejectNullNodes(JsonNode node) {
        if (node.isObject()) {
            for (var entry : node.properties()) {
                JsonNode val = entry.getValue();
                if (val == null || val.isNull()) {
                    throw V2ApiException.badRequest("INVALID_REQUEST", "字段「" + entry.getKey() + "」不应显式传入 null，请省略该字段");
                }
                rejectNullNodes(val);
            }
        } else if (node.isArray()) {
            Iterator<JsonNode> it = node.iterator();
            while (it.hasNext()) {
                JsonNode item = it.next();
                if (item == null || item.isNull()) {
                    throw V2ApiException.badRequest("INVALID_REQUEST", "数组字段中不允许包含 null");
                }
                rejectNullNodes(item);
            }
        }
    }
}
