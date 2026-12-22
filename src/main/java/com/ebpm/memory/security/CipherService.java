package com.ebpm.memory.security;

import com.ebpm.memory.config.EbpmProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 轮次输入、消息正文与短期证据明细的 AES-256-GCM 加密工具及请求体摘要生成器。
 * 生产环境要求显式配置 ebpm.security.encryption-key；非生产未配置时在进程内随机生成临时密钥。
 */
@Component
public class CipherService {

    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final String PREFIX = "v2gcm:";

    private final SecretKey aesKey;
    private final byte[] hmacKey;
    private final SecureRandom random = new SecureRandom();

    public CipherService(EbpmProperties properties) {
        String rawKey = properties.getSecurity().getEncryptionKey();
        if (rawKey == null || rawKey.isBlank()) {
            if (properties.isProdMode()) {
                this.aesKey = null;
                this.hmacKey = new byte[32];
                random.nextBytes(this.hmacKey);
            } else {
                byte[] ephemeral = new byte[32];
                random.nextBytes(ephemeral);
                this.aesKey = new SecretKeySpec(ephemeral, "AES");
                this.hmacKey = ephemeral;
            }
        } else {
            byte[] derived = sha256(rawKey.getBytes(StandardCharsets.UTF_8));
            this.aesKey = new SecretKeySpec(derived, "AES");
            this.hmacKey = derived;
        }
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) {
            return "";
        }
        SecretKey key = requireAesKey();
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buf = ByteBuffer.allocate(iv.length + ct.length);
            buf.put(iv);
            buf.put(ct);
            return PREFIX + Base64.getEncoder().encodeToString(buf.array());
        } catch (Exception ex) {
            throw new IllegalStateException("数据加密失败", ex);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) {
            return "";
        }
        if (!ciphertext.startsWith(PREFIX)) {
            throw new IllegalStateException("密文格式不受支持");
        }
        SecretKey key = requireAesKey();
        try {
            byte[] all = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length()));
            if (all.length <= GCM_IV_BYTES) {
                throw new IllegalStateException("密文长度异常");
            }
            byte[] iv = new byte[GCM_IV_BYTES];
            byte[] ct = new byte[all.length - GCM_IV_BYTES];
            System.arraycopy(all, 0, iv, 0, GCM_IV_BYTES);
            System.arraycopy(all, GCM_IV_BYTES, ct, 0, ct.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] pt = cipher.doFinal(ct);
            return new String(pt, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("数据解密失败", ex);
        }
    }

    public boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public String encryptNullable(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        if (plaintext.isEmpty() || plaintext.startsWith(PREFIX)) {
            return plaintext;
        }
        return encrypt(plaintext);
    }

    public String decryptIfEncrypted(String value) {
        if (value == null) {
            return null;
        }
        if (value.isEmpty() || !value.startsWith(PREFIX)) {
            return value;
        }
        return decrypt(value);
    }

    public String digestBody(String canonicalJson) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            byte[] raw = mac.doFinal((canonicalJson == null ? "" : canonicalJson).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (Exception ex) {
            throw new IllegalStateException("摘要计算失败", ex);
        }
    }

    public String sha256Hex(String input) {
        return HexFormat.of().formatHex(sha256((input == null ? "" : input).getBytes(StandardCharsets.UTF_8)));
    }

    private SecretKey requireAesKey() {
        if (aesKey == null) {
            throw new IllegalStateException("生产模式必须配置 ebpm.security.encryption-key");
        }
        return aesKey;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
