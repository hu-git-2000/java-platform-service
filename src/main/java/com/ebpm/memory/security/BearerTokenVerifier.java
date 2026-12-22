package com.ebpm.memory.security;

import com.ebpm.memory.config.EbpmProperties;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Bearer HS256 JWT 验签器：校验签名与有效期，提取可信 tenant_id 与 user_id。
 * 未配置密钥或验签失败时一律拒绝（失败关闭）。
 */
@Component
public class BearerTokenVerifier {

    public record VerifiedClaims(String tenantId, String userId, Set<String> opsRoles, Set<String> opsTenants) {
        public VerifiedClaims(String tenantId, String userId) {
            this(tenantId, userId, Set.of(), Set.of());
        }

        public VerifiedClaims {
            opsRoles = opsRoles == null ? Set.of() : Set.copyOf(opsRoles);
            opsTenants = opsTenants == null ? Set.of() : Set.copyOf(opsTenants);
        }
    }

    private final EbpmProperties properties;
    private final ObjectMapper objectMapper;

    public BearerTokenVerifier(EbpmProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public Optional<VerifiedClaims> verify(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            return Optional.empty();
        }
        String secret = properties.getAuth().getJwtSecret();
        if (secret == null || secret.isBlank()) {
            return Optional.empty();
        }
        String token = authorizationHeader.substring("Bearer ".length()).trim();
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            String signingInput = parts[0] + "." + parts[1];
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expectedSig = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
            byte[] actualSig = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                return Optional.empty();
            }

            String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            Map<String, Object> header = objectMapper.readValue(headerJson, new TypeReference<>() {});
            if (!"HS256".equals(header.get("alg"))) {
                return Optional.empty();
            }

            String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            Map<String, Object> payload = objectMapper.readValue(payloadJson, new TypeReference<>() {});
            Object expObj = payload.get("exp");
            if (expObj instanceof Number n) {
                if (Instant.now().getEpochSecond() >= n.longValue()) {
                    return Optional.empty();
                }
            } else {
                return Optional.empty();
            }

            String userId = stringClaim(payload.get("sub"));
            if (userId == null) {
                userId = stringClaim(payload.get("user_id"));
            }
            String tenantId = stringClaim(payload.get("tenant_id"));
            if (userId == null || tenantId == null) {
                return Optional.empty();
            }
            Set<String> opsRoles = setClaim(payload.get("ops_roles"), true);
            Set<String> opsTenants = setClaim(payload.get("ops_tenants"), false);
            return Optional.of(new VerifiedClaims(tenantId, userId, opsRoles, opsTenants));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static Set<String> setClaim(Object obj, boolean uppercase) {
        if (obj == null) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        if (obj instanceof List<?> list) {
            for (Object item : list) {
                addToken(out, item == null ? null : item.toString(), uppercase);
            }
        } else if (obj instanceof String s) {
            for (String part : s.split(",")) {
                addToken(out, part, uppercase);
            }
        }
        return out.isEmpty() ? Set.of() : Set.copyOf(out);
    }

    private static void addToken(Set<String> target, String raw, boolean uppercase) {
        if (raw == null) {
            return;
        }
        String trimmed = raw.trim();
        if (!trimmed.isEmpty()) {
            target.add(uppercase ? trimmed.toUpperCase(Locale.ROOT) : trimmed);
        }
    }

    private static String stringClaim(Object obj) {
        if (obj == null) {
            return null;
        }
        String s = String.valueOf(obj).trim();
        return s.isEmpty() ? null : s;
    }
}
