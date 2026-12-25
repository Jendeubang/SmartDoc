package com.javaee.documentservice.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 文档内容与原始字节的 SHA-256 指纹计算工具，用于知识库去重。
 */
public final class DocumentHashUtil {

    private DocumentHashUtil() {}

    public static String sha256Bytes(byte[] data) {
        if (data == null || data.length == 0) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public static String sha256Text(String content) {
        if (content == null) return null;
        String normalized = content.replace("\r\n", "\n").trim();
        if (normalized.isEmpty()) return null;
        return sha256Bytes(normalized.getBytes(StandardCharsets.UTF_8));
    }
}
