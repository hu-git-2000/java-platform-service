package com.ebpm.memory.model;
import java.util.List;

/**
 * 经过后端可信鉴权后的当前请求身份（绝不信任大模型或前端伪造的部门权限）
 */
public record UserContext(
        String tenantId,
        String userId,
        String displayName,
        List<String> allowedDepts
) {
}