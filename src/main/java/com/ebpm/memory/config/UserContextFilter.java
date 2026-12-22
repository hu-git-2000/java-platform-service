package com.ebpm.memory.config;

import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.BearerTokenVerifier;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 请求身份鉴权与用户上下文注入过滤器。
 * - 生产配置强制使用 Bearer 认证（禁用 X-User-Id 调试头），并在后台轮次与重读时显式重查权限。
 * - 仅在非生产环境显式启用 allow-dev-header=true 时，允许通过 X-User-Id 映射账号。
 */
@Component
public class UserContextFilter extends OncePerRequestFilter {

    private final JdbcTemplate jdbcTemplate;
    private final EbpmProperties properties;
    private final BearerTokenVerifier bearerTokenVerifier;

    public UserContextFilter(
            JdbcTemplate jdbcTemplate,
            EbpmProperties properties,
            BearerTokenVerifier bearerTokenVerifier) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
        this.bearerTokenVerifier = bearerTokenVerifier;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if ("/api/health".equals(path)) {
            return true;
        }
        if (properties.getDemo().isEnabled() && "/api/demo/users".equals(path)) {
            return true;
        }
        return !path.startsWith("/api/") && !path.startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String authHeader = request.getHeader("Authorization");

        String expectedSecret = properties.getAuth().getInternalSharedSecret();
        if (path.startsWith("/internal/") && expectedSecret != null && !expectedSecret.isBlank()) {
            String actualSecret = request.getHeader("X-Internal-Secret");
            if (actualSecret == null || !MessageDigest.isEqual(
                    expectedSecret.getBytes(StandardCharsets.UTF_8),
                    actualSecret.getBytes(StandardCharsets.UTF_8))) {
                writeUnauthorized(response, "内部服务共享密钥校验失败");
                return;
            }
        }

        String userId = null;
        String tenantId = null;
        Set<String> opsRoles = Set.of();
        Set<String> opsTenants = Set.of();

        Optional<BearerTokenVerifier.VerifiedClaims> bearerClaims = bearerTokenVerifier.verify(authHeader);
        if (bearerClaims.isPresent()) {
            tenantId = bearerClaims.get().tenantId();
            userId = bearerClaims.get().userId();
            opsRoles = bearerClaims.get().opsRoles();
            opsTenants = bearerClaims.get().opsTenants();
        } else if (properties.getAuth().isAllowDevHeader()) {
            String headerUser = request.getHeader("X-User-Id");
            if (headerUser != null && !headerUser.isBlank()) {
                userId = headerUser.trim();
                String headerTenant = request.getHeader("X-Tenant-Id");
                if (headerTenant != null && !headerTenant.isBlank()) {
                    tenantId = headerTenant.trim();
                }
                opsRoles = parseHeaderSet(request.getHeader("X-Ops-Roles"), true);
                opsTenants = parseHeaderSet(request.getHeader("X-Ops-Tenants"), false);
            }
        }

        if (userId == null || userId.isBlank()) {
            writeUnauthorized(response, properties.getAuth().isAllowDevHeader()
                    ? "缺少认证凭证或身份头 X-User-Id"
                    : "缺少有效 Bearer 认证凭证（生产禁用调试身份头）");
            return;
        }

        UserContext resolved = loadPrincipal(tenantId, userId);
        if (resolved == null) {
            writeUnauthorized(response, "非法或未登记的用户身份: " + userId);
            return;
        }

        try {
            UserContextHolder.set(resolved);
            OpsContextHolder.set(new OpsContextHolder.OpsPrincipal(
                    resolved.tenantId(), resolved.userId(), opsRoles, opsTenants
            ));
            filterChain.doFilter(request, response);
        } finally {
            OpsContextHolder.clear();
            UserContextHolder.clear();
        }
    }

    private static Set<String> parseHeaderSet(String raw, boolean uppercase) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(uppercase ? trimmed.toUpperCase(Locale.ROOT) : trimmed);
            }
        }
        return out.isEmpty() ? Set.of() : Set.copyOf(out);
    }

    private UserContext loadPrincipal(String tenantId, String userId) {
        String v2Reg = jdbcTemplate.queryForObject("SELECT to_regclass('memory_v2.subject_principal')", String.class);
        if (v2Reg != null) {
            List<UserContext> v2Users = tenantId != null
                    ? jdbcTemplate.query(
                            "SELECT tenant_id, user_id, display_name, allowed_depts FROM memory_v2.subject_principal WHERE tenant_id = ? AND user_id = ?",
                            (rs, rowNum) -> mapUser(rs.getString("tenant_id"), rs.getString("user_id"),
                                    rs.getString("display_name"), rs.getString("allowed_depts")),
                            tenantId, userId)
                    : jdbcTemplate.query(
                            "SELECT tenant_id, user_id, display_name, allowed_depts FROM memory_v2.subject_principal WHERE user_id = ? ORDER BY tenant_id",
                            (rs, rowNum) -> mapUser(rs.getString("tenant_id"), rs.getString("user_id"),
                                    rs.getString("display_name"), rs.getString("allowed_depts")),
                            userId);
            if (tenantId == null && v2Users.size() > 1) {
                return null; // 跨租户重名且未指定租户时拒绝猜测
            }
            if (!v2Users.isEmpty()) {
                return v2Users.getFirst();
            }
        }

        if (properties.getDemo().isEnabled()) {
            String v1Reg = jdbcTemplate.queryForObject("SELECT to_regclass('sys_user')", String.class);
            if (v1Reg != null) {
                List<UserContext> v1Users = tenantId != null
                        ? jdbcTemplate.query(
                                "SELECT tenant_id, user_id, display_name, allowed_depts FROM sys_user WHERE tenant_id = ? AND user_id = ?",
                                (rs, rowNum) -> mapUser(rs.getString("tenant_id"), rs.getString("user_id"),
                                        rs.getString("display_name"), rs.getString("allowed_depts")),
                                tenantId, userId)
                        : jdbcTemplate.query(
                                "SELECT tenant_id, user_id, display_name, allowed_depts FROM sys_user WHERE user_id = ? ORDER BY tenant_id",
                                (rs, rowNum) -> mapUser(rs.getString("tenant_id"), rs.getString("user_id"),
                                        rs.getString("display_name"), rs.getString("allowed_depts")),
                                userId);
                if (tenantId == null && v1Users.size() > 1) {
                    return null;
                }
                if (!v1Users.isEmpty()) {
                    return v1Users.getFirst();
                }
            }
        }
        return null;
    }

    private static UserContext mapUser(String tenantId, String userId, String displayName, String deptsRaw) {
        List<String> depts = deptsRaw == null ? List.of() : Arrays.stream(deptsRaw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        return new UserContext(tenantId, userId, displayName, depts);
    }

    private void writeUnauthorized(HttpServletResponse response, String msg) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"" + msg.replace("\"", "'") + "\"}");
    }
}
